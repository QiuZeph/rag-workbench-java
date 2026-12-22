<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import { RouterLink } from 'vue-router';
import type {
  DocumentItem,
  DocumentStatus,
  ParseJobStatus,
  ParserMode,
  PipelineType,
  ReviewMode,
} from '@/shared/contracts';
import {
  ApiClientError,
  approveDocument,
  deleteDocument,
  getDocumentJob,
  listDocuments,
  parseDocument,
  rechunkDocument,
  reindexDocument,
  updateDocumentAccess,
  uploadDocument,
} from '@/lib/api-client';
import {
  ACCESS_ROLE_PATTERN,
  DEPARTMENT_OPTIONS,
  DEPARTMENT_SHORT_LABEL,
  DOCUMENT_ROLE_OPTIONS,
  DOCUMENT_STATUS_META,
  ENRICHMENT_STATUS_META,
  formatBytes,
  formatTimestamp,
  JOB_STAGE_LABEL,
  normalizeDocDepartment,
  normalizeDocRoles,
  PIPELINE_META,
  QUALITY_STATUS_META,
  REVIEW_MODE_META,
} from '@/lib/format';
import AppIcon from '@vue-app/components/AppIcon.vue';
import ArchivalBadge from '@vue-app/components/ArchivalBadge.vue';
import DocumentStatusBadge from '@vue-app/components/DocumentStatusBadge.vue';

const PIPELINE_LIST: PipelineType[] = [
  'general_section',
  'policy_clause',
  'table_kv',
  'scan_ocr',
];

const REVIEW_MODE_LIST: ReviewMode[] = ['on_risk', 'auto', 'manual'];

const QUALITY_STATUS_LIST = ['passed', 'warning', 'review_required', 'error'] as const;

const ALL_STATUSES: DocumentStatus[] = [
  'uploaded',
  'parsing',
  'parsed',
  'reviewing',
  'approved',
  'indexing',
  'indexed',
  'archived',
  'parse_failed',
  'index_failed',
];

const ACCEPTED_EXT = '.pdf,.docx,.xlsx,.csv,.md,.txt';

const ROLE_PRESETS: Array<{ label: string; roles: string[] }> = [
  { label: '全员可见', roles: ['all'] },
  { label: '财务 + 管理', roles: ['finance', 'admin'] },
  { label: '运维 + 管理', roles: ['ops', 'admin'] },
  { label: '仅管理员', roles: ['admin'] },
];

interface ParseDialogState {
  doc: DocumentItem;
  pipelineType: PipelineType;
  parserMode: ParserMode;
  enableOcrFix: boolean;
  showAdvanced: boolean;
  parentTarget: string;
  childTarget: string;
  overlap: string;
  xlsxMode: string;
  xlsxRowsPerChunk: string;
  xlsxQuestionCol: string;
  xlsxAnswerCol: string;
  enableUrlSubdocs: boolean;
}

interface RechunkDialogState {
  doc: DocumentItem;
  pipelineType: PipelineType;
  parentTarget: string;
  childTarget: string;
  overlap: string;
  forceOverwrite: boolean;
  saving: boolean;
  error: string | null;
}

interface AccessDialogState {
  doc: DocumentItem;
  department: string;
  accessRoles: string[];
  reviewMode: ReviewMode;
  customRole: string;
  saving: boolean;
  error: string | null;
}

function toggleRoleSelection(current: string[], target: string): string[] {
  if (target === 'all') return ['all'];
  const withoutAll = current.filter((r) => r !== 'all');
  const next = withoutAll.includes(target)
    ? withoutAll.filter((r) => r !== target)
    : [...withoutAll, target];
  return next.length > 0 ? next : ['all'];
}

function getExtBadgeStyle(ext: string): string {
  switch (ext.toLowerCase()) {
    case 'pdf':
      return 'bg-[#fff1f2] text-[#be123c] border-[#fecdd3]';
    case 'docx':
    case 'doc':
      return 'bg-[#eff6ff] text-[#1d4ed8] border-[#bfdbfe]';
    case 'xlsx':
    case 'csv':
      return 'bg-[#ecfdf5] text-[#047857] border-[#a7f3d0]';
    default:
      return 'bg-[var(--accent-primary-soft)] text-[var(--accent-primary)] border-[var(--accent-primary-border)]';
  }
}

const fileInputRef = ref<HTMLInputElement | null>(null);
const docs = ref<DocumentItem[]>([]);
const loading = ref(true);
const errorMsg = ref<string | null>(null);

// Filters
const searchQuery = ref('');
const statusFilter = ref<DocumentStatus | ''>('');
const pipelineFilter = ref<PipelineType | ''>('');
const departmentFilter = ref('');
const reviewModeFilter = ref<ReviewMode | ''>('');
const qualityStatusFilter = ref('');
const pendingReviewOnly = ref(false);

// Upload dock
const uploadPipeline = ref<PipelineType>('general_section');
const uploadReviewMode = ref<ReviewMode>('on_risk');
const uploadDepartment = ref('general');
const uploadRoles = ref<string[]>(['all']);
const dragging = ref(false);
const uploading = ref(false);
const uploadNotice = ref<{ doc: DocumentItem; deduplicated: boolean } | null>(null);

// Active job polling map
const jobsByDoc = ref<Record<string, ParseJobStatus>>({});
const busyDocId = ref<string | null>(null);
const parseDialog = ref<ParseDialogState | null>(null);
const rechunkDialog = ref<RechunkDialogState | null>(null);
const accessDialog = ref<AccessDialogState | null>(null);
const toast = ref<string | null>(null);

let toastTimer: number | null = null;
let pollTimer: number | null = null;
let fetchController: AbortController | null = null;

function showToast(msg: string) {
  toast.value = msg;
  if (toastTimer !== null) window.clearTimeout(toastTimer);
  toastTimer = window.setTimeout(() => {
    toast.value = null;
  }, 4500);
}

async function fetchDocs() {
  fetchController?.abort();
  const controller = new AbortController();
  fetchController = controller;
  try {
    const { items } = await listDocuments(undefined, controller.signal);
    if (controller.signal.aborted) return;
    docs.value = items;
    errorMsg.value = null;
  } catch (err) {
    if (controller.signal.aborted) return;
    errorMsg.value = err instanceof Error ? err.message : '加载文档列表失败';
  } finally {
    if (!controller.signal.aborted) loading.value = false;
  }
}

const activeJobDocIds = computed(() => {
  const ids = new Set<string>();
  for (const d of docs.value) {
    if (d.status === 'parsing' || d.status === 'indexing') {
      ids.add(d.id);
    }
  }
  for (const [docId, job] of Object.entries(jobsByDoc.value)) {
    if (job.state === 'queued' || job.state === 'running') {
      ids.add(docId);
    }
  }
  return Array.from(ids);
});

function stopPolling() {
  if (pollTimer !== null) {
    window.clearInterval(pollTimer);
    pollTimer = null;
  }
}

watch(
  activeJobDocIds,
  (ids) => {
    stopPolling();
    if (ids.length === 0) return;

    async function pollOnce() {
      const results = await Promise.all(
        ids.map(async (docId) => {
          try {
            const { job } = await getDocumentJob(docId);
            return { docId, job };
          } catch {
            return { docId, job: null };
          }
        }),
      );

      let shouldRefreshDocs = false;
      const next = { ...jobsByDoc.value };
      for (const { docId, job } of results) {
        if (job) {
          const prevJob = jobsByDoc.value[docId];
          if (
            (job.state === 'done' || job.state === 'failed') &&
            (!prevJob || prevJob.state !== job.state || prevJob.jobId !== job.jobId)
          ) {
            shouldRefreshDocs = true;
          }
          next[docId] = job;
        } else {
          shouldRefreshDocs = true;
        }
      }
      jobsByDoc.value = next;

      if (shouldRefreshDocs) {
        await fetchDocs();
      }
    }

    void pollOnce();
    pollTimer = window.setInterval(() => {
      void pollOnce();
    }, 900);
  },
  { immediate: true },
);

function handleKeyDown(event: KeyboardEvent) {
  if (event.key !== 'Escape') return;
  if (parseDialog.value) parseDialog.value = null;
  if (rechunkDialog.value && !rechunkDialog.value.saving) rechunkDialog.value = null;
  if (accessDialog.value && !accessDialog.value.saving) accessDialog.value = null;
}

onMounted(() => {
  void fetchDocs();
  document.addEventListener('keydown', handleKeyDown);
});

onBeforeUnmount(() => {
  fetchController?.abort();
  stopPolling();
  if (toastTimer !== null) window.clearTimeout(toastTimer);
  document.removeEventListener('keydown', handleKeyDown);
});

async function handleFileUpload(file: File) {
  uploading.value = true;
  errorMsg.value = null;
  try {
    const result = await uploadDocument(file, {
      pipelineType: uploadPipeline.value,
      department: uploadDepartment.value,
      accessRoles: uploadRoles.value,
      reviewMode: uploadReviewMode.value,
    });
    uploadNotice.value = { doc: result.document, deduplicated: result.deduplicated };
    const docDept = normalizeDocDepartment(result.document.department);
    const docRoles = normalizeDocRoles(result.document.accessRoles);
    showToast(
      result.deduplicated
        ? `检测到相同 sha256，已幂等复用「${result.document.name}」（${docDept} / ${docRoles.join(', ')}）`
        : `已上传「${result.document.name}」（v${result.document.version} · ${docDept} / ${docRoles.join(', ')}）`,
    );
    await fetchDocs();
  } catch (err) {
    errorMsg.value = err instanceof Error ? err.message : '文档上传失败';
  } finally {
    uploading.value = false;
    if (fileInputRef.value) fileInputRef.value.value = '';
  }
}

function handleFileInputChange(event: Event) {
  const input = event.target as HTMLInputElement;
  const chosen = input.files?.[0];
  if (chosen) void handleFileUpload(chosen);
}

function handleDrop(event: DragEvent) {
  dragging.value = false;
  const dropped = event.dataTransfer?.files?.[0];
  if (dropped) void handleFileUpload(dropped);
}

function openParseDialog(doc: DocumentItem) {
  parseDialog.value = {
    doc,
    pipelineType: doc.pipelineType,
    parserMode: 'auto',
    enableOcrFix: doc.pipelineType === 'scan_ocr',
    showAdvanced: false,
    parentTarget: '',
    childTarget: '',
    overlap: '',
    xlsxMode: '',
    xlsxRowsPerChunk: '',
    xlsxQuestionCol: '',
    xlsxAnswerCol: '',
    enableUrlSubdocs: false,
  };
}

async function handleTriggerParse() {
  const dlg = parseDialog.value;
  if (!dlg) return;
  const parentTarget = dlg.parentTarget.trim() ? Number(dlg.parentTarget) : undefined;
  const childTarget = dlg.childTarget.trim() ? Number(dlg.childTarget) : undefined;
  const overlap = dlg.overlap.trim() ? Number(dlg.overlap) : undefined;
  const xlsxRowsPerChunk = dlg.xlsxRowsPerChunk.trim() ? Number(dlg.xlsxRowsPerChunk) : undefined;

  if (
    parentTarget !== undefined &&
    childTarget !== undefined &&
    Number.isFinite(parentTarget) &&
    Number.isFinite(childTarget) &&
    childTarget > parentTarget
  ) {
    errorMsg.value = '子块目标长度（childTarget）不能大于父块目标长度（parentTarget）。';
    return;
  }

  busyDocId.value = dlg.doc.id;
  parseDialog.value = null;
  errorMsg.value = null;
  try {
    const { jobId } = await parseDocument(dlg.doc.id, {
      pipelineType: dlg.pipelineType,
      parserMode: dlg.parserMode,
      enableOcrFix: dlg.enableOcrFix,
      parentTarget: Number.isFinite(parentTarget) ? parentTarget : undefined,
      childTarget: Number.isFinite(childTarget) ? childTarget : undefined,
      overlap: Number.isFinite(overlap) ? overlap : undefined,
      xlsxMode: dlg.xlsxMode.trim() || undefined,
      xlsxRowsPerChunk: Number.isFinite(xlsxRowsPerChunk) ? xlsxRowsPerChunk : undefined,
      xlsxQuestionCol: dlg.xlsxQuestionCol.trim() || undefined,
      xlsxAnswerCol: dlg.xlsxAnswerCol.trim() || undefined,
      enableUrlSubdocs: dlg.enableUrlSubdocs || undefined,
    });
    jobsByDoc.value = {
      ...jobsByDoc.value,
      [dlg.doc.id]: {
        jobId,
        docId: dlg.doc.id,
        type: 'parse',
        state: 'queued',
        stage: 'upload_check',
        progress: 5,
        message: '解析任务已入队…',
        retryCount: 0,
        startedAt: Date.now(),
        finishedAt: null,
      },
    };
    showToast(`已启动异步解析（任务 ${jobId.slice(0, 8)}）`);
    await fetchDocs();
  } catch (err) {
    errorMsg.value = err instanceof Error ? err.message : '启动解析失败';
  } finally {
    busyDocId.value = null;
  }
}

function openRechunkDialog(doc: DocumentItem) {
  rechunkDialog.value = {
    doc,
    pipelineType: doc.pipelineType,
    parentTarget: '',
    childTarget: '',
    overlap: '',
    forceOverwrite: false,
    saving: false,
    error: null,
  };
}

async function handleConfirmRechunk() {
  const dlg = rechunkDialog.value;
  if (!dlg || dlg.saving) return;

  const parentTarget = dlg.parentTarget.trim() ? Number(dlg.parentTarget) : undefined;
  const childTarget = dlg.childTarget.trim() ? Number(dlg.childTarget) : undefined;
  const overlap = dlg.overlap.trim() ? Number(dlg.overlap) : undefined;
  if (
    parentTarget !== undefined &&
    childTarget !== undefined &&
    Number.isFinite(parentTarget) &&
    Number.isFinite(childTarget) &&
    childTarget > parentTarget
  ) {
    dlg.error = '子块目标长度（childTarget）不能大于父块目标长度（parentTarget）。';
    return;
  }

  dlg.saving = true;
  dlg.error = null;
  try {
    const res = await rechunkDocument(dlg.doc.id, {
      pipelineType: dlg.pipelineType,
      parentTarget: Number.isFinite(parentTarget) ? parentTarget : undefined,
      childTarget: Number.isFinite(childTarget) ? childTarget : undefined,
      overlap: Number.isFinite(overlap) ? overlap : undefined,
      forceOverwrite: dlg.forceOverwrite,
    });
    if (res.jobId) {
      jobsByDoc.value = {
        ...jobsByDoc.value,
        [dlg.doc.id]: {
          jobId: res.jobId,
          docId: dlg.doc.id,
          type: 'index',
          state: 'queued',
          stage: 'embedding',
          progress: 10,
          message: '重新切片已通过质检并自动入队索引…',
          retryCount: 0,
          startedAt: Date.now(),
          finishedAt: null,
        },
      };
    }
    rechunkDialog.value = null;
    showToast(
      `已从 Layout 快照重新切片「${res.document.name}」（共 ${res.chunks.length} 块 · 状态 ${res.document.status}）`,
    );
    await fetchDocs();
  } catch (err) {
    dlg.saving = false;
    if (err instanceof ApiClientError && err.code === 'MANUAL_EDITS_PROTECTED') {
      dlg.error = `${err.message} 如确认覆盖，请勾选下方「强制覆盖已发布/人工修订分块」后重试。`;
    } else {
      dlg.error = err instanceof Error ? err.message : '重新切片失败';
    }
  }
}

function openAccessDialog(doc: DocumentItem) {
  accessDialog.value = {
    doc,
    department: normalizeDocDepartment(doc.department),
    accessRoles: normalizeDocRoles(doc.accessRoles),
    reviewMode: doc.reviewMode ?? 'on_risk',
    customRole: '',
    saving: false,
    error: null,
  };
}

function handleAddCustomRole() {
  const dlg = accessDialog.value;
  if (!dlg) return;
  const role = dlg.customRole.trim();
  if (!role) return;
  if (!ACCESS_ROLE_PATTERN.test(role)) {
    dlg.error = '角色名仅允许字母、数字、下划线和连字符（1–64 字符）。';
    return;
  }
  const base = role === 'all' ? ['all'] : dlg.accessRoles.filter((r) => r !== 'all');
  dlg.accessRoles = base.includes(role) ? base : [...base, role];
  dlg.customRole = '';
  dlg.error = null;
}

const accessDialogRolesList = computed(() => {
  if (!accessDialog.value) return [];
  return Array.from(
    new Set([
      ...DOCUMENT_ROLE_OPTIONS.map((r) => r.value),
      ...accessDialog.value.accessRoles,
    ]),
  );
});

async function handleSaveAccess() {
  const dlg = accessDialog.value;
  if (!dlg || dlg.saving) return;
  const dept = dlg.department.trim();
  if (!dept) {
    dlg.error = '请选择或填写所属部门。';
    return;
  }
  const roles = dlg.accessRoles.length > 0 ? dlg.accessRoles : ['all'];
  const invalidRole = roles.find((r) => !ACCESS_ROLE_PATTERN.test(r));
  if (invalidRole) {
    dlg.error = `角色「${invalidRole}」格式非法，仅允许字母、数字、下划线和连字符。`;
    return;
  }

  dlg.saving = true;
  dlg.error = null;
  try {
    const res = await updateDocumentAccess(dlg.doc.id, {
      department: dept,
      accessRoles: roles,
      reviewMode: dlg.reviewMode,
    });
    docs.value = docs.value.map((item) => (item.id === res.document.id ? res.document : item));
    accessDialog.value = null;
    const updatedDept = normalizeDocDepartment(res.document.department);
    const updatedRoles = normalizeDocRoles(res.document.accessRoles);
    const modeLabel = REVIEW_MODE_META[res.document.reviewMode ?? dlg.reviewMode].shortLabel;
    showToast(
      `已更新「${res.document.name}」元数据（${updatedDept} / ${updatedRoles.join(', ')} · ${modeLabel}），同步索引分块 ${res.syncedChunks} 条`,
    );
    await fetchDocs();
  } catch (err) {
    dlg.saving = false;
    dlg.error = err instanceof Error ? err.message : '更新文档权限失败，请重试';
  }
}

async function handleApprove(doc: DocumentItem) {
  busyDocId.value = doc.id;
  errorMsg.value = null;
  try {
    const res = await approveDocument(doc.id, true, { expectedVersion: doc.version });
    if (res.jobId) {
      jobsByDoc.value = {
        ...jobsByDoc.value,
        [doc.id]: {
          jobId: res.jobId,
          docId: doc.id,
          type: 'index',
          state: 'queued',
          stage: 'embedding',
          progress: 10,
          message: '审核通过，正在入队索引…',
          retryCount: 0,
          startedAt: Date.now(),
          finishedAt: null,
        },
      };
    }
    showToast(`「${doc.name}」已审核通过，正在批量写入 ES 与 Milvus`);
    await fetchDocs();
  } catch (err) {
    errorMsg.value =
      err instanceof ApiClientError
        ? `${err.code}: ${err.message}`
        : err instanceof Error
          ? err.message
          : '审批入库失败';
  } finally {
    busyDocId.value = null;
  }
}

async function handleReindex(doc: DocumentItem) {
  busyDocId.value = doc.id;
  errorMsg.value = null;
  try {
    const { jobId } = await reindexDocument(doc.id);
    jobsByDoc.value = {
      ...jobsByDoc.value,
      [doc.id]: {
        jobId,
        docId: doc.id,
        type: 'index',
        state: 'queued',
        stage: 'embedding',
        progress: 10,
        message: '正在重新计算向量与倒排索引…',
        retryCount: 0,
        startedAt: Date.now(),
        finishedAt: null,
      },
    };
    showToast(`已触发「${doc.name}」重算索引`);
    await fetchDocs();
  } catch (err) {
    errorMsg.value = err instanceof Error ? err.message : '重算索引失败';
  } finally {
    busyDocId.value = null;
  }
}

async function handleDelete(doc: DocumentItem) {
  busyDocId.value = doc.id;
  errorMsg.value = null;
  try {
    await deleteDocument(doc.id);
    showToast(`已删除「${doc.name}」及其关联索引`);
    await fetchDocs();
  } catch (err) {
    errorMsg.value = err instanceof Error ? err.message : '删除文档失败';
  } finally {
    busyDocId.value = null;
  }
}

const availableDepartments = computed(() => {
  const set = new Set<string>(DEPARTMENT_OPTIONS.map((d) => d.value));
  for (const d of docs.value) {
    set.add(normalizeDocDepartment(d.department));
  }
  return Array.from(set);
});

const filteredDocs = computed(() => {
  const q = searchQuery.value.trim().toLowerCase();
  return docs.value.filter((d) => {
    if (statusFilter.value && d.status !== statusFilter.value) return false;
    if (pipelineFilter.value && d.pipelineType !== pipelineFilter.value) return false;
    if (reviewModeFilter.value && (d.reviewMode ?? 'on_risk') !== reviewModeFilter.value) {
      return false;
    }
    if (qualityStatusFilter.value && d.qualityStatus !== qualityStatusFilter.value) return false;
    if (pendingReviewOnly.value && d.status !== 'reviewing' && d.status !== 'parsed') return false;
    if (departmentFilter.value && normalizeDocDepartment(d.department) !== departmentFilter.value) {
      return false;
    }
    if (q && !d.name.toLowerCase().includes(q) && !d.sha256.toLowerCase().includes(q)) {
      return false;
    }
    return true;
  });
});

const summary = computed(() => {
  let totalChunks = 0;
  let totalReview = 0;
  let indexedCount = 0;
  for (const d of docs.value) {
    totalChunks += d.chunkCount;
    totalReview += d.needsReviewCount;
    if (d.status === 'indexed') indexedCount += 1;
  }
  return { total: docs.value.length, indexedCount, totalChunks, totalReview };
});

function isDocRunning(doc: DocumentItem): boolean {
  const job = jobsByDoc.value[doc.id];
  return (
    doc.status === 'parsing' ||
    doc.status === 'indexing' ||
    job?.state === 'queued' ||
    job?.state === 'running'
  );
}

function canApproveDoc(doc: DocumentItem): boolean {
  return (
    doc.status === 'parsed' ||
    doc.status === 'reviewing' ||
    doc.status === 'approved' ||
    doc.status === 'index_failed'
  );
}

function canReindexDoc(doc: DocumentItem): boolean {
  return (
    doc.chunkCount > 0 &&
    doc.status !== 'parsing' &&
    doc.status !== 'indexing' &&
    doc.status !== 'uploaded'
  );
}
</script>

<template>
  <div class="mx-auto flex w-full max-w-[1440px] flex-1 flex-col gap-5 px-4 py-5 lg:px-6">
    <!-- Header strip with live KPI metrics -->
    <div class="flex flex-wrap items-center justify-between gap-4 border-b border-[var(--rule-hairline)] pb-4">
      <div>
        <h1 class="font-editorial text-[22px] font-semibold text-[var(--ink-primary)]">
          文档上传与预处理中台
        </h1>
        <p class="mt-1 text-[13px] text-[var(--ink-secondary)]">
          按文档类型路由 4 类业务解析流水线，异步追踪解析与向量化状态，直达分块审核台。
        </p>
      </div>

      <div class="flex flex-wrap items-center gap-2.5 text-[12px]">
        <div class="flex items-center gap-2 rounded-xl border border-[var(--rule-hairline)] bg-[var(--surface-panel)] px-3.5 py-2 shadow-2xs">
          <span class="text-[var(--ink-tertiary)]">档案总数</span>
          <span class="font-mono-data text-[15px] font-semibold text-[var(--ink-primary)]">
            {{ summary.total }}
          </span>
        </div>
        <div class="flex items-center gap-2 rounded-xl border border-[var(--status-verified-border)] bg-[var(--status-verified-bg)]/60 px-3.5 py-2">
          <span class="text-[var(--status-verified)]">已入库</span>
          <span class="font-mono-data text-[15px] font-semibold text-[var(--status-verified)]">
            {{ summary.indexedCount }}
          </span>
        </div>
        <div class="flex items-center gap-2 rounded-xl border border-[var(--rule-hairline)] bg-[var(--surface-panel)] px-3.5 py-2 shadow-2xs">
          <span class="text-[var(--ink-tertiary)]">总切片</span>
          <span class="font-mono-data text-[15px] font-semibold text-[var(--ink-primary)]">
            {{ summary.totalChunks }}
          </span>
        </div>
        <div class="flex items-center gap-2 rounded-xl border border-[var(--status-warn-border)] bg-[var(--status-warn-bg)]/70 px-3.5 py-2">
          <span class="text-[var(--status-warn)]">待审块</span>
          <span class="font-mono-data text-[15px] font-semibold text-[var(--status-warn)]">
            {{ summary.totalReview }}
          </span>
        </div>
      </div>
    </div>

    <div
      v-if="errorMsg"
      class="flex items-center justify-between gap-3 rounded-xl border border-[var(--status-danger-border)] bg-[var(--status-danger-bg)] px-4 py-2.5 text-[13px] text-[var(--status-danger)]"
    >
      <span class="flex items-center gap-2">
        <AppIcon name="alert" :size="15" />
        {{ errorMsg }}
      </span>
      <button type="button" class="text-[12px] font-medium underline" @click="errorMsg = null">
        关闭
      </button>
    </div>

    <div
      v-if="toast"
      class="flex items-center gap-2 rounded-xl border border-[var(--status-verified-border)] bg-[var(--status-verified-bg)] px-4 py-2.5 text-[13px] text-[var(--status-verified)]"
    >
      <AppIcon name="check" :size="15" />
      <span>{{ toast }}</span>
    </div>

    <!-- Main 2-column layout -->
    <div class="grid grid-cols-1 gap-5 lg:grid-cols-12">
      <!-- Left ingestion dock -->
      <aside class="lg:col-span-4 xl:col-span-3">
        <div class="rounded-2xl border border-[var(--rule-hairline)] bg-[var(--surface-panel)] p-4 shadow-[var(--shadow-card)]">
          <div class="flex items-center gap-2">
            <span class="flex h-7 w-7 items-center justify-center rounded-lg bg-[var(--accent-primary-soft)] text-[var(--accent-primary)]">
              <AppIcon name="upload" :size="14" />
            </span>
            <h2 class="font-editorial text-[15.5px] font-semibold text-[var(--ink-primary)]">
              上传档案与路由配置
            </h2>
          </div>
          <p class="mt-1.5 text-[12px] leading-relaxed text-[var(--ink-secondary)]">
            支持 PDF、DOCX、XLSX、CSV、MD、TXT（单文件上限 50 MB，基于 sha256 自动去重）。
          </p>

          <!-- Dropzone -->
          <div
            :class="[
              'mt-4 flex flex-col items-center justify-center rounded-xl border-2 border-dashed px-4 py-5 text-center transition-all',
              dragging
                ? 'border-[var(--accent-primary)] bg-[var(--accent-primary-soft)]/70'
                : 'border-[var(--rule-strong)] bg-[var(--surface-subtle)] hover:border-[var(--accent-primary-border)] hover:bg-[var(--accent-primary-soft)]/25',
            ]"
            @dragover.prevent="dragging = true"
            @dragleave="dragging = false"
            @drop.prevent="handleDrop"
          >
            <span class="flex h-10 w-10 items-center justify-center rounded-xl bg-[var(--surface-panel)] text-[var(--accent-primary)] shadow-2xs ring-1 ring-[var(--rule-hairline)]">
              <AppIcon name="upload" :size="18" />
            </span>
            <p class="mt-2.5 text-[13px] font-medium text-[var(--ink-primary)]">
              {{ uploading ? '正在校验哈希并落盘…' : '拖拽文件至此，或点击选取' }}
            </p>
            <p class="font-mono-data mt-1 text-[10.5px] text-[var(--ink-tertiary)]">
              .pdf · .docx · .xlsx · .csv · .md · .txt
            </p>
            <input
              id="doc-file-input"
              ref="fileInputRef"
              type="file"
              :accept="ACCEPTED_EXT"
              :disabled="uploading"
              class="sr-only"
              @change="handleFileInputChange"
            />
            <label
              for="doc-file-input"
              class="mt-3 inline-flex cursor-pointer items-center gap-1.5 rounded-lg bg-[var(--accent-primary)] px-3.5 py-1.5 text-[12px] font-medium text-white shadow-xs transition-colors hover:bg-[var(--accent-primary-hover)]"
            >
              选择本地文件
            </label>
          </div>

          <!-- Deduplication & version receipt -->
          <div
            v-if="uploadNotice"
            class="mt-3.5 rounded-xl border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] p-3 text-[12px]"
          >
            <div class="flex items-center justify-between gap-2">
              <span class="font-medium text-[var(--ink-primary)]">最近上传回执</span>
              <ArchivalBadge :tone="uploadNotice.deduplicated ? 'warn' : 'success'" mono>
                {{
                  uploadNotice.deduplicated
                    ? 'sha256 去重复用'
                    : `v${uploadNotice.doc.version} 新建`
                }}
              </ArchivalBadge>
            </div>
            <p class="mt-1.5 truncate font-medium text-[var(--ink-primary)]">
              {{ uploadNotice.doc.name }}
            </p>
            <div class="mt-1.5 flex flex-wrap items-center gap-1.5">
              <ArchivalBadge tone="neutral" mono>
                部门:{{ normalizeDocDepartment(uploadNotice.doc.department) }}
              </ArchivalBadge>
              <ArchivalBadge
                :tone="
                  normalizeDocRoles(uploadNotice.doc.accessRoles).includes('all')
                    ? 'neutral'
                    : 'accent'
                "
                mono
              >
                角色:{{ normalizeDocRoles(uploadNotice.doc.accessRoles).join(',') }}
              </ArchivalBadge>
            </div>
            <p class="font-mono-data mt-1.5 break-all text-[10px] text-[var(--ink-tertiary)]">
              sha256: {{ uploadNotice.doc.sha256.slice(0, 24) }}…
            </p>
          </div>

          <!-- Pipeline selector -->
          <fieldset class="mt-4 space-y-2 border-t border-[var(--rule-hairline)] pt-4">
            <legend class="mb-1.5 text-[12px] font-semibold text-[var(--ink-primary)]">
              业务预处理流水线
            </legend>
            <label
              v-for="pType in PIPELINE_LIST"
              :key="pType"
              :class="[
                'block cursor-pointer rounded-xl border px-3 py-2 transition-colors',
                uploadPipeline === pType
                  ? 'border-[var(--accent-primary-border)] bg-[var(--accent-primary-soft)]/55'
                  : 'border-[var(--rule-hairline)] bg-[var(--surface-subtle)] hover:border-[var(--rule-strong)] hover:bg-[var(--surface-panel)]',
              ]"
            >
              <div class="flex items-center justify-between gap-2">
                <span class="flex items-center gap-2 text-[12px] font-medium text-[var(--ink-primary)]">
                  <input
                    v-model="uploadPipeline"
                    type="radio"
                    name="pipelineType"
                    :value="pType"
                    class="accent-[var(--accent-primary)]"
                  />
                  {{ PIPELINE_META[pType].label }}
                </span>
                <span class="font-mono-data text-[10px] text-[var(--ink-tertiary)]">
                  {{ pType }}
                </span>
              </div>
              <p class="mt-1 pl-5 text-[11px] leading-relaxed text-[var(--ink-secondary)]">
                {{ PIPELINE_META[pType].description }}
              </p>
            </label>
          </fieldset>

          <!-- Review mode selector -->
          <div class="mt-4 space-y-2 rounded-xl border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] p-3">
            <div class="flex items-center justify-between gap-2">
              <span class="text-[12px] font-semibold text-[var(--ink-primary)]">入库审核模式</span>
              <span class="font-mono-data text-[10px] text-[var(--ink-tertiary)]">默认 ON_RISK</span>
            </div>
            <select
              v-model="uploadReviewMode"
              aria-label="选择文档审核模式"
              class="w-full rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-panel)] px-2.5 py-1.5 text-[12px] text-[var(--ink-primary)] focus:border-[var(--accent-primary)] focus:outline-none"
            >
              <option v-for="m in REVIEW_MODE_LIST" :key="m" :value="m">
                {{ REVIEW_MODE_META[m].label }}
              </option>
            </select>
            <p class="text-[10.5px] leading-relaxed text-[var(--ink-secondary)]">
              {{ REVIEW_MODE_META[uploadReviewMode].description }}
            </p>
          </div>

          <!-- Access metadata (ACL) -->
          <div class="mt-3.5 space-y-3 rounded-xl border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] p-3">
            <div class="flex items-center justify-between gap-2">
              <span class="flex items-center gap-1.5 text-[12px] font-semibold text-[var(--ink-primary)]">
                <AppIcon name="shield" :size="13" class="text-[var(--accent-primary)]" />
                权限元数据（ACL）
              </span>
              <span class="font-mono-data text-[10px] text-[var(--ink-tertiary)]">
                {{ uploadRoles.includes('all') ? '全员可检索' : `受限 · ${uploadRoles.length} 角色` }}
              </span>
            </div>

            <div>
              <label
                for="upload-department-select"
                class="mb-1 block text-[11px] font-medium text-[var(--ink-secondary)]"
              >
                所属部门
              </label>
              <select
                id="upload-department-select"
                v-model="uploadDepartment"
                class="w-full rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-panel)] px-2.5 py-1.5 text-[12px] text-[var(--ink-primary)] focus:border-[var(--accent-primary)] focus:outline-none"
              >
                <option v-for="dept in DEPARTMENT_OPTIONS" :key="dept.value" :value="dept.value">
                  {{ dept.label }}
                </option>
              </select>
            </div>

            <div>
              <span class="mb-1.5 block text-[11px] font-medium text-[var(--ink-secondary)]">
                允许访问角色
              </span>
              <div class="flex flex-wrap gap-1.5">
                <button
                  v-for="roleOpt in DOCUMENT_ROLE_OPTIONS"
                  :key="roleOpt.value"
                  type="button"
                  :aria-pressed="uploadRoles.includes(roleOpt.value)"
                  :class="[
                    'font-mono-data rounded-full border px-2.5 py-0.5 text-[11px] transition-colors',
                    uploadRoles.includes(roleOpt.value)
                      ? 'border-[var(--accent-primary-border)] bg-[var(--accent-primary-soft)] font-semibold text-[var(--accent-primary)]'
                      : 'border-[var(--rule-hairline)] bg-[var(--surface-panel)] text-[var(--ink-secondary)] hover:border-[var(--rule-strong)]',
                  ]"
                  @click="uploadRoles = toggleRoleSelection(uploadRoles, roleOpt.value)"
                >
                  {{ roleOpt.shortLabel }}
                </button>
              </div>
              <div class="mt-2 flex flex-wrap items-center gap-1.5 text-[10.5px] text-[var(--ink-tertiary)]">
                <span>快速预设：</span>
                <button
                  v-for="preset in ROLE_PRESETS"
                  :key="preset.label"
                  type="button"
                  class="underline decoration-dotted underline-offset-2 transition-colors hover:text-[var(--accent-primary)]"
                  @click="uploadRoles = [...preset.roles]"
                >
                  {{ preset.label }}
                </button>
              </div>
            </div>
          </div>
        </div>
      </aside>

      <!-- Right document ledger -->
      <section class="flex min-w-0 flex-col lg:col-span-8 xl:col-span-9">
        <!-- Filter bar -->
        <div class="mb-3.5 flex flex-wrap items-center justify-between gap-2.5 rounded-2xl border border-[var(--rule-hairline)] bg-[var(--surface-panel)] px-3.5 py-3 shadow-[var(--shadow-card)]">
          <div class="relative min-w-[200px] flex-1">
            <AppIcon
              name="search"
              :size="14"
              class="pointer-events-none absolute left-3 top-1/2 -translate-y-1/2 text-[var(--ink-tertiary)]"
            />
            <input
              v-model="searchQuery"
              type="search"
              placeholder="按文件名或 sha256 前缀筛选…"
              class="w-full rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] py-1.5 pl-8 pr-3 text-[12px] text-[var(--ink-primary)] placeholder:text-[var(--ink-tertiary)] focus:border-[var(--accent-primary)] focus:bg-[var(--surface-panel)] focus:outline-none"
            />
          </div>

          <div class="flex flex-wrap items-center gap-2">
            <select
              v-model="statusFilter"
              aria-label="按状态筛选"
              class="rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-2.5 py-1.5 text-[12px] text-[var(--ink-primary)] focus:border-[var(--accent-primary)] focus:outline-none"
            >
              <option value="">全部状态（{{ ALL_STATUSES.length }} 态）</option>
              <option v-for="st in ALL_STATUSES" :key="st" :value="st">
                {{ DOCUMENT_STATUS_META[st].label }}
              </option>
            </select>

            <select
              v-model="pipelineFilter"
              aria-label="按流水线筛选"
              class="rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-2.5 py-1.5 text-[12px] text-[var(--ink-primary)] focus:border-[var(--accent-primary)] focus:outline-none"
            >
              <option value="">全部流水线</option>
              <option v-for="p in PIPELINE_LIST" :key="p" :value="p">
                {{ PIPELINE_META[p].shortLabel }}
              </option>
            </select>

            <select
              v-model="departmentFilter"
              aria-label="按部门筛选"
              class="rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-2.5 py-1.5 text-[12px] text-[var(--ink-primary)] focus:border-[var(--accent-primary)] focus:outline-none"
            >
              <option value="">全部部门</option>
              <option v-for="dept in availableDepartments" :key="dept" :value="dept">
                {{
                  DEPARTMENT_SHORT_LABEL[dept]
                    ? `${DEPARTMENT_SHORT_LABEL[dept]}（${dept}）`
                    : dept
                }}
              </option>
            </select>

            <select
              v-model="reviewModeFilter"
              aria-label="按审核模式筛选"
              class="rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-2.5 py-1.5 text-[12px] text-[var(--ink-primary)] focus:border-[var(--accent-primary)] focus:outline-none"
            >
              <option value="">全部审核模式</option>
              <option v-for="m in REVIEW_MODE_LIST" :key="m" :value="m">
                {{ REVIEW_MODE_META[m].shortLabel }}
              </option>
            </select>

            <select
              v-model="qualityStatusFilter"
              aria-label="按质检状态筛选"
              class="rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-2.5 py-1.5 text-[12px] text-[var(--ink-primary)] focus:border-[var(--accent-primary)] focus:outline-none"
            >
              <option value="">全部质检态</option>
              <option v-for="qs in QUALITY_STATUS_LIST" :key="qs" :value="qs">
                {{ QUALITY_STATUS_META[qs].label }}
              </option>
            </select>

            <label
              :class="[
                'flex cursor-pointer items-center gap-1.5 rounded-lg border px-2.5 py-1.5 text-[12px] transition-colors',
                pendingReviewOnly
                  ? 'border-[var(--status-warn-border)] bg-[var(--status-warn-bg)] font-medium text-[var(--status-warn)]'
                  : 'border-[var(--rule-hairline)] bg-[var(--surface-subtle)] text-[var(--ink-secondary)] hover:border-[var(--rule-strong)]',
              ]"
            >
              <input
                v-model="pendingReviewOnly"
                type="checkbox"
                class="h-3.5 w-3.5 accent-[var(--accent-primary)]"
              />
              <span>仅待审核</span>
            </label>

            <button
              type="button"
              class="inline-flex items-center gap-1 rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-panel)] px-2.5 py-1.5 text-[12px] font-medium text-[var(--ink-secondary)] transition-colors hover:border-[var(--rule-strong)] hover:text-[var(--ink-primary)]"
              @click="fetchDocs()"
            >
              <AppIcon name="refresh" :size="13" />
              刷新
            </button>
          </div>
        </div>

        <!-- Ledger -->
        <div class="overflow-hidden rounded-2xl border border-[var(--rule-hairline)] bg-[var(--surface-panel)] shadow-[var(--shadow-card)]">
          <div v-if="loading" class="p-12 text-center text-[13px] text-[var(--ink-secondary)]">
            正在读取文档台账…
          </div>

          <div v-else-if="filteredDocs.length === 0" class="p-12 text-center">
            <span class="mx-auto mb-3 flex h-11 w-11 items-center justify-center rounded-xl bg-[var(--accent-primary-soft)] text-[var(--accent-primary)]">
              <AppIcon name="document" :size="20" />
            </span>
            <p class="font-editorial text-[15px] font-semibold text-[var(--ink-primary)]">
              暂无匹配文档
            </p>
            <p class="mt-1 text-[12px] text-[var(--ink-secondary)]">
              可在左侧上传新文档，或清空当前筛选条件。
            </p>
          </div>

          <div v-else class="divide-y divide-[var(--rule-hairline)]">
            <article
              v-for="doc in filteredDocs"
              :key="doc.id"
              class="p-4 transition-colors hover:bg-[var(--surface-hover)]/65"
            >
              <div class="flex flex-wrap items-start justify-between gap-3">
                <div class="flex min-w-0 flex-1 items-start gap-3">
                  <!-- File-type badge -->
                  <span
                    :class="[
                      'font-mono-data mt-0.5 flex h-9 w-9 shrink-0 items-center justify-center rounded-xl border text-[10px] font-bold uppercase',
                      getExtBadgeStyle(doc.ext),
                    ]"
                  >
                    {{ doc.ext.slice(0, 4) }}
                  </span>

                  <div class="min-w-0 flex-1">
                    <div class="flex flex-wrap items-center gap-1.5">
                      <h3 class="truncate text-[14px] font-semibold text-[var(--ink-primary)]">
                        {{ doc.name }}
                      </h3>
                      <ArchivalBadge tone="neutral" mono>v{{ doc.version }}</ArchivalBadge>
                      <DocumentStatusBadge :status="doc.status" />
                      <ArchivalBadge tone="info">
                        {{ PIPELINE_META[doc.pipelineType].shortLabel }}
                      </ArchivalBadge>
                      <ArchivalBadge
                        v-if="doc.reviewMode"
                        :tone="doc.reviewMode === 'manual' ? 'warn' : 'neutral'"
                        mono
                      >
                        {{ REVIEW_MODE_META[doc.reviewMode].shortLabel }}
                      </ArchivalBadge>
                      <ArchivalBadge
                        v-if="doc.qualityStatus"
                        :tone="QUALITY_STATUS_META[doc.qualityStatus]?.tone ?? 'neutral'"
                        mono
                      >
                        {{ QUALITY_STATUS_META[doc.qualityStatus]?.label ?? doc.qualityStatus
                        }}{{ doc.qualityIssueCount ? `(${doc.qualityIssueCount})` : '' }}
                      </ArchivalBadge>
                      <ArchivalBadge
                        v-if="doc.approvalSource"
                        :tone="doc.approvalSource === 'auto' ? 'success' : 'info'"
                        mono
                      >
                        {{ doc.approvalSource === 'auto' ? '自动放行' : '人工审批' }}
                      </ArchivalBadge>
                      <ArchivalBadge
                        v-if="doc.enrichmentStatus && ENRICHMENT_STATUS_META[doc.enrichmentStatus]"
                        :tone="ENRICHMENT_STATUS_META[doc.enrichmentStatus].tone"
                      >
                        {{ ENRICHMENT_STATUS_META[doc.enrichmentStatus].label }}
                      </ArchivalBadge>
                      <ArchivalBadge tone="neutral" mono>
                        部门:{{
                          DEPARTMENT_SHORT_LABEL[normalizeDocDepartment(doc.department)] ??
                          normalizeDocDepartment(doc.department)
                        }}{{
                          DEPARTMENT_SHORT_LABEL[normalizeDocDepartment(doc.department)]
                            ? `(${normalizeDocDepartment(doc.department)})`
                            : ''
                        }}
                      </ArchivalBadge>
                      <ArchivalBadge
                        :tone="normalizeDocRoles(doc.accessRoles).includes('all') ? 'success' : 'accent'"
                        mono
                      >
                        角色:{{ normalizeDocRoles(doc.accessRoles).join(',') }}
                      </ArchivalBadge>
                    </div>

                    <div class="mt-2 flex flex-wrap items-center gap-x-4 gap-y-1 text-[12px] text-[var(--ink-secondary)]">
                      <span class="font-mono-data">
                        {{ doc.ext.toUpperCase() }} · {{ formatBytes(doc.bytes) }}
                      </span>
                      <span class="font-mono-data" :title="doc.sha256">
                        sha256:{{ doc.sha256.slice(0, 10) }}
                      </span>
                      <span class="font-mono-data">页数 {{ doc.pageCount ?? '—' }}</span>
                      <span class="font-mono-data">分块 {{ doc.chunkCount }}</span>
                      <span
                        :class="[
                          'font-mono-data',
                          doc.needsReviewCount > 0
                            ? 'font-semibold text-[var(--status-warn)]'
                            : '',
                        ]"
                      >
                        待审 {{ doc.needsReviewCount }}
                      </span>
                      <span v-if="doc.parser" class="font-mono-data text-[11px] text-[var(--ink-tertiary)]">
                        parser:{{ doc.parser }}
                      </span>
                      <span class="font-mono-data text-[11px] text-[var(--ink-tertiary)]">
                        更新 {{ formatTimestamp(doc.updatedAt) }}
                      </span>
                    </div>

                    <p
                      v-if="doc.docSummary"
                      class="mt-2 rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-3 py-1.5 text-[11.5px] leading-relaxed text-[var(--ink-secondary)]"
                    >
                      <span class="font-medium text-[var(--ink-primary)]">文档摘要：</span>
                      {{ doc.docSummary }}
                      <span
                        v-if="doc.docKeywords && doc.docKeywords.length > 0"
                        class="font-mono-data ml-2 text-[10.5px] text-[var(--accent-primary)]"
                      >
                        {{ doc.docKeywords.map((k) => `#${k}`).join(' ') }}
                      </span>
                    </p>

                    <p
                      v-if="doc.sourceUrl"
                      class="font-mono-data mt-1.5 truncate text-[10.5px] text-[var(--ink-tertiary)]"
                    >
                      来源 URL: {{ doc.sourceUrl }}
                    </p>

                    <p
                      v-if="doc.errorMsg"
                      class="mt-2 rounded-lg border border-[var(--status-danger-border)] bg-[var(--status-danger-bg)] px-3 py-1.5 text-[12px] text-[var(--status-danger)]"
                    >
                      {{ doc.errorMsg }}
                    </p>
                  </div>
                </div>

                <!-- Actions -->
                <div class="flex flex-wrap items-center gap-1.5">
                  <button
                    type="button"
                    :disabled="isDocRunning(doc) || busyDocId === doc.id"
                    class="inline-flex items-center gap-1 rounded-lg border border-[var(--rule-strong)] bg-[var(--surface-panel)] px-2.5 py-1.5 text-[12px] font-medium text-[var(--ink-primary)] transition-colors hover:bg-[var(--surface-recessed)] disabled:opacity-45"
                    @click="openParseDialog(doc)"
                  >
                    <AppIcon name="sliders" :size="13" />
                    {{
                      doc.status === 'uploaded' || doc.status === 'parse_failed'
                        ? '解析'
                        : '重新解析'
                    }}
                  </button>

                  <RouterLink
                    :to="`/docs/${encodeURIComponent(doc.id)}/review`"
                    class="inline-flex items-center gap-1 rounded-lg border border-[var(--accent-primary-border)] bg-[var(--accent-primary-soft)] px-2.5 py-1.5 text-[12px] font-medium text-[var(--accent-primary)] transition-colors hover:bg-[var(--accent-primary)] hover:text-white"
                  >
                    <AppIcon name="review" :size="13" />
                    进入审核台
                  </RouterLink>

                  <button
                    v-if="canApproveDoc(doc)"
                    type="button"
                    :disabled="isDocRunning(doc) || busyDocId === doc.id"
                    class="inline-flex items-center gap-1 rounded-lg bg-[var(--status-verified)] px-2.5 py-1.5 text-[12px] font-medium text-white shadow-2xs transition-opacity hover:opacity-90 disabled:opacity-45"
                    @click="handleApprove(doc)"
                  >
                    <AppIcon name="check" :size="13" />
                    审批入库
                  </button>

                  <button
                    type="button"
                    :disabled="isDocRunning(doc) || busyDocId === doc.id"
                    class="inline-flex items-center gap-1 rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-2.5 py-1.5 text-[12px] text-[var(--ink-secondary)] transition-colors hover:border-[var(--rule-strong)] hover:bg-[var(--surface-panel)] hover:text-[var(--ink-primary)] disabled:opacity-45"
                    @click="openAccessDialog(doc)"
                  >
                    <AppIcon name="shield" :size="13" />
                    权限与审核
                  </button>

                  <button
                    v-if="doc.layoutSnapshotKey"
                    type="button"
                    :disabled="isDocRunning(doc) || busyDocId === doc.id"
                    class="inline-flex items-center gap-1 rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-2.5 py-1.5 text-[12px] text-[var(--ink-secondary)] transition-colors hover:border-[var(--rule-strong)] hover:bg-[var(--surface-panel)] hover:text-[var(--ink-primary)] disabled:opacity-45"
                    @click="openRechunkDialog(doc)"
                  >
                    <AppIcon name="refresh" :size="13" />
                    重新切片
                  </button>

                  <button
                    v-if="canReindexDoc(doc)"
                    type="button"
                    :disabled="isDocRunning(doc) || busyDocId === doc.id"
                    class="inline-flex items-center gap-1 rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-2.5 py-1.5 text-[12px] text-[var(--ink-secondary)] transition-colors hover:border-[var(--rule-strong)] hover:bg-[var(--surface-panel)] hover:text-[var(--ink-primary)] disabled:opacity-45"
                    @click="handleReindex(doc)"
                  >
                    <AppIcon name="refresh" :size="13" />
                    重算索引
                  </button>

                  <button
                    type="button"
                    :disabled="isDocRunning(doc) || busyDocId === doc.id"
                    :aria-label="`删除 ${doc.name}`"
                    class="inline-flex items-center gap-1 rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-2.5 py-1.5 text-[12px] text-[var(--status-danger)] transition-colors hover:border-[var(--status-danger-border)] hover:bg-[var(--status-danger-bg)] disabled:opacity-45"
                    @click="handleDelete(doc)"
                  >
                    <AppIcon name="trash" :size="13" />
                    删除
                  </button>
                </div>
              </div>

              <!-- Real-time async job progress bar -->
              <div
                v-if="jobsByDoc[doc.id]"
                class="mt-3 rounded-xl border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-3.5 py-2.5"
              >
                <div class="flex flex-wrap items-center justify-between gap-2 text-[11px]">
                  <div class="flex items-center gap-2">
                    <ArchivalBadge
                      :tone="
                        jobsByDoc[doc.id].state === 'done'
                          ? 'success'
                          : jobsByDoc[doc.id].state === 'failed'
                            ? 'danger'
                            : 'info'
                      "
                      mono
                    >
                      {{ jobsByDoc[doc.id].type === 'parse' ? 'PARSE' : 'INDEX' }} ·
                      {{ JOB_STAGE_LABEL[jobsByDoc[doc.id].stage] }}
                    </ArchivalBadge>
                    <span class="text-[var(--ink-secondary)]">
                      {{ jobsByDoc[doc.id].message }}
                    </span>
                  </div>
                  <span class="font-mono-data font-semibold text-[var(--ink-primary)]">
                    {{ jobsByDoc[doc.id].progress }}%
                  </span>
                </div>
                <div class="mt-2 h-1.5 w-full overflow-hidden rounded-full bg-[var(--surface-recessed)]">
                  <div
                    :class="[
                      'h-full rounded-full transition-all duration-300',
                      jobsByDoc[doc.id].state === 'failed'
                        ? 'bg-[var(--status-danger)]'
                        : jobsByDoc[doc.id].state === 'done'
                          ? 'bg-[var(--status-verified)]'
                          : 'bg-[var(--accent-primary)]',
                    ]"
                    :style="{
                      width: `${Math.max(4, Math.min(100, jobsByDoc[doc.id].progress))}%`,
                    }"
                  />
                </div>
              </div>
            </article>
          </div>
        </div>
      </section>
    </div>

    <!-- Parse configuration modal -->
    <div
      v-if="parseDialog"
      class="fixed inset-0 z-50 flex items-center justify-center bg-slate-950/35 p-4 backdrop-blur-[2px]"
      role="dialog"
      aria-modal="true"
      aria-labelledby="parse-modal-title"
      @click.self="parseDialog = null"
    >
      <div class="max-h-[90vh] w-full max-w-md overflow-y-auto rounded-2xl border border-[var(--rule-hairline)] bg-[var(--surface-panel)] p-5 shadow-[var(--shadow-modal)]">
        <div class="flex items-start justify-between gap-3">
          <div class="min-w-0">
            <h2
              id="parse-modal-title"
              class="font-editorial text-[16.5px] font-semibold text-[var(--ink-primary)]"
            >
              配置异步解析流水线
            </h2>
            <p class="mt-1 truncate text-[12px] text-[var(--ink-secondary)]">
              目标文档：{{ parseDialog.doc.name }}
            </p>
          </div>
          <button
            type="button"
            aria-label="关闭解析配置弹窗"
            class="rounded-lg p-1 text-[var(--ink-tertiary)] hover:bg-[var(--surface-hover)] hover:text-[var(--ink-primary)]"
            @click="parseDialog = null"
          >
            <AppIcon name="close" :size="15" />
          </button>
        </div>

        <div class="mt-4 space-y-3.5 text-[12px]">
          <div>
            <label class="mb-1 block font-medium text-[var(--ink-primary)]">业务流水线</label>
            <select
              v-model="parseDialog.pipelineType"
              class="w-full rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-2.5 py-2 text-[var(--ink-primary)] focus:border-[var(--accent-primary)] focus:outline-none"
            >
              <option v-for="p in PIPELINE_LIST" :key="p" :value="p">
                {{ PIPELINE_META[p].label }}（{{ p }}）
              </option>
            </select>
          </div>

          <div>
            <label class="mb-1 block font-medium text-[var(--ink-primary)]">
              解析器档位（parserMode）
            </label>
            <select
              v-model="parseDialog.parserMode"
              class="w-full rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-2.5 py-2 text-[var(--ink-primary)] focus:border-[var(--accent-primary)] focus:outline-none"
            >
              <option value="auto">auto（按文本密度自动路由）</option>
              <option value="pdfjs">pdfjs（原生文本流与坐标提取）</option>
              <option value="vlm_ocr">vlm_ocr（云端多模态视觉 OCR）</option>
              <option value="mineru">mineru（复杂公式/多栏版面解析）</option>
            </select>
          </div>

          <label class="flex cursor-pointer items-center justify-between rounded-xl border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-3.5 py-2.5">
            <div>
              <span class="font-medium text-[var(--ink-primary)]">启用双轨 OCR 纠错</span>
              <p class="mt-0.5 text-[11px] text-[var(--ink-tertiary)]">
                对疑似识别错字执行规则 + LLM 复核并标记差异摘要
              </p>
            </div>
            <input
              v-model="parseDialog.enableOcrFix"
              type="checkbox"
              class="h-4 w-4 accent-[var(--accent-primary)]"
            />
          </label>

          <details
            class="rounded-xl border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] p-3"
          >
            <summary class="cursor-pointer font-medium text-[var(--ink-secondary)]">
              高级切片与表格 / URL 参数（可选）
            </summary>
            <div class="mt-3 space-y-2.5">
              <div class="grid grid-cols-3 gap-2">
                <div>
                  <label class="mb-1 block text-[11px] text-[var(--ink-secondary)]">父块长度</label>
                  <input
                    v-model="parseDialog.parentTarget"
                    type="number"
                    min="1"
                    max="10000"
                    placeholder="1000"
                    class="font-mono-data w-full rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-panel)] px-2 py-1 text-[11.5px]"
                  />
                </div>
                <div>
                  <label class="mb-1 block text-[11px] text-[var(--ink-secondary)]">子块长度</label>
                  <input
                    v-model="parseDialog.childTarget"
                    type="number"
                    min="1"
                    max="3000"
                    placeholder="220"
                    class="font-mono-data w-full rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-panel)] px-2 py-1 text-[11.5px]"
                  />
                </div>
                <div>
                  <label class="mb-1 block text-[11px] text-[var(--ink-secondary)]">重叠率</label>
                  <input
                    v-model="parseDialog.overlap"
                    type="number"
                    min="0"
                    max="0.9"
                    step="0.05"
                    placeholder="0.15"
                    class="font-mono-data w-full rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-panel)] px-2 py-1 text-[11.5px]"
                  />
                </div>
              </div>

              <div
                v-if="
                  parseDialog.doc.ext.toLowerCase() === 'xlsx' ||
                  parseDialog.doc.ext.toLowerCase() === 'csv'
                "
                class="grid grid-cols-2 gap-2"
              >
                <div>
                  <label class="mb-1 block text-[11px] text-[var(--ink-secondary)]">表格模式</label>
                  <select
                    v-model="parseDialog.xlsxMode"
                    class="w-full rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-panel)] px-2 py-1 text-[11.5px]"
                  >
                    <option value="">默认</option>
                    <option value="row_kv">row_kv（行转 KV）</option>
                    <option value="qa">qa（问答列对）</option>
                  </select>
                </div>
                <div>
                  <label class="mb-1 block text-[11px] text-[var(--ink-secondary)]">每块行数</label>
                  <input
                    v-model="parseDialog.xlsxRowsPerChunk"
                    type="number"
                    min="1"
                    max="1000"
                    placeholder="默认"
                    class="font-mono-data w-full rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-panel)] px-2 py-1 text-[11.5px]"
                  />
                </div>
              </div>

              <label class="flex cursor-pointer items-center gap-2 text-[11.5px] text-[var(--ink-secondary)]">
                <input
                  v-model="parseDialog.enableUrlSubdocs"
                  type="checkbox"
                  class="accent-[var(--accent-primary)]"
                />
                抓取文档内安全链接作为子文档（enableUrlSubdocs）
              </label>
            </div>
          </details>
        </div>

        <div class="mt-5 flex items-center justify-end gap-2 border-t border-[var(--rule-hairline)] pt-3.5">
          <button
            type="button"
            class="rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-3.5 py-1.5 text-[12px] font-medium text-[var(--ink-secondary)] hover:text-[var(--ink-primary)]"
            @click="parseDialog = null"
          >
            取消
          </button>
          <button
            type="button"
            class="rounded-lg bg-[var(--accent-primary)] px-4 py-1.5 text-[12px] font-medium text-white shadow-xs transition-colors hover:bg-[var(--accent-primary-hover)]"
            @click="handleTriggerParse"
          >
            启动异步解析
          </button>
        </div>
      </div>
    </div>

    <!-- Rechunk modal (Layout snapshot re-chunking with forceOverwrite safety) -->
    <div
      v-if="rechunkDialog"
      class="fixed inset-0 z-50 flex items-center justify-center bg-slate-950/35 p-4 backdrop-blur-[2px]"
      role="dialog"
      aria-modal="true"
      aria-labelledby="rechunk-modal-title"
      @click.self="!rechunkDialog.saving && (rechunkDialog = null)"
    >
      <div class="w-full max-w-md rounded-2xl border border-[var(--rule-hairline)] bg-[var(--surface-panel)] p-5 shadow-[var(--shadow-modal)]">
        <div class="flex items-start justify-between gap-3">
          <div class="min-w-0">
            <h2
              id="rechunk-modal-title"
              class="font-editorial text-[16px] font-semibold text-[var(--ink-primary)]"
            >
              从 Layout 快照重新切片
            </h2>
            <p class="mt-1 truncate text-[12px] text-[var(--ink-secondary)]">
              目标文档：{{ rechunkDialog.doc.name }}（零解析器重复调用）
            </p>
          </div>
          <button
            type="button"
            :disabled="rechunkDialog.saving"
            aria-label="关闭重新切片弹窗"
            class="rounded-lg p-1 text-[var(--ink-tertiary)] hover:bg-[var(--surface-hover)] hover:text-[var(--ink-primary)]"
            @click="rechunkDialog = null"
          >
            <AppIcon name="close" :size="15" />
          </button>
        </div>

        <div
          v-if="rechunkDialog.error"
          class="mt-3 flex items-start gap-1.5 rounded-lg border border-[var(--status-danger-border)] bg-[var(--status-danger-bg)] px-3 py-2 text-[12px] text-[var(--status-danger)]"
        >
          <AppIcon name="alert" :size="14" class="mt-0.5 shrink-0" />
          <span>{{ rechunkDialog.error }}</span>
        </div>

        <div class="mt-4 space-y-3.5 text-[12px]">
          <div>
            <label class="mb-1 block font-medium text-[var(--ink-primary)]">切片流水线</label>
            <select
              v-model="rechunkDialog.pipelineType"
              :disabled="rechunkDialog.saving"
              class="w-full rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-2.5 py-2 text-[var(--ink-primary)] focus:border-[var(--accent-primary)] focus:outline-none"
            >
              <option v-for="p in PIPELINE_LIST" :key="p" :value="p">
                {{ PIPELINE_META[p].label }}（{{ p }}）
              </option>
            </select>
          </div>

          <div class="grid grid-cols-3 gap-2">
            <div>
              <label class="mb-1 block text-[11px] font-medium text-[var(--ink-secondary)]">
                父块目标长度
              </label>
              <input
                v-model="rechunkDialog.parentTarget"
                type="number"
                min="1"
                max="10000"
                placeholder="默认"
                :disabled="rechunkDialog.saving"
                class="font-mono-data w-full rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-2 py-1.5 text-[11.5px]"
              />
            </div>
            <div>
              <label class="mb-1 block text-[11px] font-medium text-[var(--ink-secondary)]">
                子块目标长度
              </label>
              <input
                v-model="rechunkDialog.childTarget"
                type="number"
                min="1"
                max="3000"
                placeholder="默认"
                :disabled="rechunkDialog.saving"
                class="font-mono-data w-full rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-2 py-1.5 text-[11.5px]"
              />
            </div>
            <div>
              <label class="mb-1 block text-[11px] font-medium text-[var(--ink-secondary)]">
                重叠率
              </label>
              <input
                v-model="rechunkDialog.overlap"
                type="number"
                min="0"
                max="0.9"
                step="0.05"
                placeholder="默认"
                :disabled="rechunkDialog.saving"
                class="font-mono-data w-full rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-2 py-1.5 text-[11.5px]"
              />
            </div>
          </div>

          <label class="flex cursor-pointer items-start gap-2 rounded-xl border border-[var(--status-warn-border)] bg-[var(--status-warn-bg)]/60 px-3 py-2.5">
            <input
              v-model="rechunkDialog.forceOverwrite"
              type="checkbox"
              :disabled="rechunkDialog.saving"
              class="mt-0.5 h-4 w-4 accent-[var(--accent-primary)]"
            />
            <div>
              <span class="font-medium text-[var(--ink-primary)]">
                强制覆盖已发布 / 人工修订分块（forceOverwrite）
              </span>
              <p class="mt-0.5 text-[11px] text-[var(--ink-secondary)]">
                对已入库、已归档或已人工编辑的文档需显式确认覆盖；重切片后的候选分块需审核发布后才参与检索。
              </p>
            </div>
          </label>
        </div>

        <div class="mt-5 flex items-center justify-end gap-2 border-t border-[var(--rule-hairline)] pt-3.5">
          <button
            type="button"
            :disabled="rechunkDialog.saving"
            class="rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-3.5 py-1.5 text-[12px] font-medium text-[var(--ink-secondary)] hover:text-[var(--ink-primary)] disabled:opacity-45"
            @click="rechunkDialog = null"
          >
            取消
          </button>
          <button
            type="button"
            :disabled="rechunkDialog.saving"
            class="rounded-lg bg-[var(--accent-primary)] px-4 py-1.5 text-[12px] font-medium text-white shadow-xs transition-colors hover:bg-[var(--accent-primary-hover)] disabled:opacity-45"
            @click="handleConfirmRechunk"
          >
            {{ rechunkDialog.saving ? '重新切片中…' : '执行重新切片' }}
          </button>
        </div>
      </div>
    </div>

    <!-- Access & ReviewMode metadata edit modal -->
    <div
      v-if="accessDialog"
      class="fixed inset-0 z-50 flex items-center justify-center bg-slate-950/35 p-4 backdrop-blur-[2px]"
      role="dialog"
      aria-modal="true"
      aria-labelledby="access-modal-title"
      @click.self="!accessDialog.saving && (accessDialog = null)"
    >
      <div class="w-full max-w-md rounded-2xl border border-[var(--rule-hairline)] bg-[var(--surface-panel)] p-5 shadow-[var(--shadow-modal)]">
        <div class="flex items-start justify-between gap-3">
          <div class="flex items-center gap-2.5">
            <span class="flex h-8 w-8 items-center justify-center rounded-lg bg-[var(--accent-primary-soft)] text-[var(--accent-primary)]">
              <AppIcon name="shield" :size="16" />
            </span>
            <div class="min-w-0">
              <h2
                id="access-modal-title"
                class="font-editorial text-[16px] font-semibold text-[var(--ink-primary)]"
              >
                文档权限与审核模式设置
              </h2>
              <p class="truncate text-[11.5px] text-[var(--ink-secondary)]">
                目标文档：{{ accessDialog.doc.name }}
              </p>
            </div>
          </div>
          <button
            type="button"
            :disabled="accessDialog.saving"
            aria-label="关闭权限设置弹窗"
            class="rounded-lg p-1 text-[var(--ink-tertiary)] hover:bg-[var(--surface-hover)] hover:text-[var(--ink-primary)] disabled:opacity-45"
            @click="accessDialog = null"
          >
            <AppIcon name="close" :size="15" />
          </button>
        </div>
        <p class="mt-2.5 text-[11.5px] text-[var(--ink-tertiary)]">
          保存后将同步更新 ES 与 Milvus 标量权限字段与文档审核策略，并在检索前置过滤中即时生效。
        </p>

        <div
          v-if="accessDialog.error"
          class="mt-3 flex items-center gap-1.5 rounded-lg border border-[var(--status-danger-border)] bg-[var(--status-danger-bg)] px-3 py-2 text-[12px] text-[var(--status-danger)]"
        >
          <AppIcon name="alert" :size="14" class="shrink-0" />
          <span>{{ accessDialog.error }}</span>
        </div>

        <div class="mt-4 space-y-4 text-[12px]">
          <div>
            <label
              for="modal-department-select"
              class="mb-1 block font-medium text-[var(--ink-primary)]"
            >
              所属部门（department）
            </label>
            <select
              id="modal-department-select"
              v-model="accessDialog.department"
              :disabled="accessDialog.saving"
              class="w-full rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-2.5 py-2 text-[var(--ink-primary)] focus:border-[var(--accent-primary)] focus:outline-none"
              @change="accessDialog.error = null"
            >
              <option v-for="dept in DEPARTMENT_OPTIONS" :key="dept.value" :value="dept.value">
                {{ dept.label }}
              </option>
              <option
                v-if="!DEPARTMENT_OPTIONS.some((d) => d.value === accessDialog?.department)"
                :value="accessDialog.department"
              >
                {{ accessDialog.department }}
              </option>
            </select>
          </div>

          <div>
            <label
              for="modal-review-mode-select"
              class="mb-1 block font-medium text-[var(--ink-primary)]"
            >
              入库审核模式（reviewMode）
            </label>
            <select
              id="modal-review-mode-select"
              v-model="accessDialog.reviewMode"
              :disabled="accessDialog.saving"
              class="w-full rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-2.5 py-2 text-[var(--ink-primary)] focus:border-[var(--accent-primary)] focus:outline-none"
            >
              <option v-for="m in REVIEW_MODE_LIST" :key="m" :value="m">
                {{ REVIEW_MODE_META[m].label }}
              </option>
            </select>
          </div>

          <div>
            <div class="mb-1.5 flex items-center justify-between">
              <span class="font-medium text-[var(--ink-primary)]">允许访问角色（accessRoles）</span>
              <span class="font-mono-data text-[10px] text-[var(--ink-tertiary)]">
                已选：{{ accessDialog.accessRoles.join(', ') }}
              </span>
            </div>

            <div class="flex flex-wrap gap-1.5">
              <button
                v-for="role in accessDialogRolesList"
                :key="role"
                type="button"
                :disabled="accessDialog.saving"
                :aria-pressed="accessDialog.accessRoles.includes(role)"
                :class="[
                  'font-mono-data rounded-full border px-2.5 py-1 text-[11px] transition-colors',
                  accessDialog.accessRoles.includes(role)
                    ? 'border-[var(--accent-primary-border)] bg-[var(--accent-primary-soft)] font-semibold text-[var(--accent-primary)]'
                    : 'border-[var(--rule-hairline)] bg-[var(--surface-subtle)] text-[var(--ink-secondary)] hover:border-[var(--rule-strong)]',
                ]"
                @click="
                  accessDialog.accessRoles = toggleRoleSelection(accessDialog.accessRoles, role);
                  accessDialog.error = null;
                "
              >
                {{ role }}
              </button>
            </div>

            <div class="mt-2.5 flex flex-wrap items-center gap-2 text-[11px] text-[var(--ink-tertiary)]">
              <span>预设：</span>
              <button
                v-for="preset in ROLE_PRESETS"
                :key="preset.label"
                type="button"
                :disabled="accessDialog.saving"
                class="underline decoration-dotted underline-offset-2 hover:text-[var(--accent-primary)]"
                @click="
                  accessDialog.accessRoles = [...preset.roles];
                  accessDialog.error = null;
                "
              >
                {{ preset.label }}
              </button>
            </div>

            <div class="mt-2.5 flex gap-1.5">
              <input
                v-model="accessDialog.customRole"
                type="text"
                :disabled="accessDialog.saving"
                placeholder="添加自定义角色（如 legal_lead）…"
                class="font-mono-data flex-1 rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-2.5 py-1.5 text-[11px] text-[var(--ink-primary)] placeholder:text-[var(--ink-tertiary)] focus:border-[var(--accent-primary)] focus:outline-none"
                @keydown.enter.prevent="handleAddCustomRole"
              />
              <button
                type="button"
                :disabled="accessDialog.saving || !accessDialog.customRole.trim()"
                class="rounded-lg border border-[var(--rule-strong)] bg-[var(--surface-panel)] px-3 py-1.5 text-[11px] font-medium text-[var(--ink-primary)] hover:bg-[var(--surface-hover)] disabled:opacity-45"
                @click="handleAddCustomRole"
              >
                添加
              </button>
            </div>
          </div>
        </div>

        <div class="mt-5 flex items-center justify-end gap-2 border-t border-[var(--rule-hairline)] pt-3.5">
          <button
            type="button"
            :disabled="accessDialog.saving"
            class="rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-3.5 py-1.5 text-[12px] font-medium text-[var(--ink-secondary)] hover:text-[var(--ink-primary)] disabled:opacity-45"
            @click="accessDialog = null"
          >
            取消
          </button>
          <button
            type="button"
            :disabled="accessDialog.saving"
            class="rounded-lg bg-[var(--accent-primary)] px-4 py-1.5 text-[12px] font-medium text-white shadow-xs transition-colors hover:bg-[var(--accent-primary-hover)] disabled:opacity-45"
            @click="handleSaveAccess"
          >
            {{ accessDialog.saving ? '正在同步索引…' : '保存并同步索引' }}
          </button>
        </div>
      </div>
    </div>
  </div>
</template>
