<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import type {
  ChatEvent,
  ChatMode,
  ChunkPosition,
  CitationItem,
  DocumentItem,
  EvidenceLevel,
  RetrievalFilters,
  RetrieveDebugResult,
  RetrieveHit,
  Verification,
} from '@/shared/contracts';
import {
  ApiClientError,
  createSession,
  deleteSession,
  getSession,
  listDocuments,
  listSessions,
  streamChat,
  type SessionSummary,
} from '@/lib/api-client';
import {
  AGENTIC_STAGE_LABEL,
  DEPARTMENT_OPTIONS,
  DEPARTMENT_SHORT_LABEL,
  DOCUMENT_STATUS_META,
  formatLatencyMs,
  formatShortTime,
  normalizeDocDepartment,
  normalizeDocRoles,
  parseHeadingKeywords,
  QUERY_ROLE_OPTIONS,
  ROLE_SHORT_LABEL,
  uniqueSortedPages,
} from '@/lib/format';
import AppIcon from '@vue-app/components/AppIcon.vue';
import ArchivalBadge from '@vue-app/components/ArchivalBadge.vue';
import GateBadge from '@vue-app/components/GateBadge.vue';
import CitationText from '@vue-app/components/CitationText.vue';
import PdfCanvasOverlay from '@vue-app/components/PdfCanvasOverlay.vue';
import RetrievalDebugPanel from '@vue-app/components/RetrievalDebugPanel.vue';
import GlossaryModal from '@vue-app/components/GlossaryModal.vue';

interface StageItem {
  stage: string;
  round: number;
  totalSlots?: number;
  coveredSlots?: number;
  evidenceCount?: number;
  message?: string;
  terminationReason?: string;
  degraded?: boolean;
}

interface ChatMessageItem {
  id: string;
  role: 'user' | 'assistant';
  text: string;
  at: number;
  citations?: CitationItem[];
  meta?: {
    route: RetrieveDebugResult['route'];
    resolvedQuery: string;
    termHits: RetrieveDebugResult['termHits'];
    hydeDoc?: string | null;
    hydeRollback?: boolean;
    cacheHit?: boolean;
    appliedFilters?: RetrievalFilters;
  };
  retrieval?: {
    evidenceLevel: EvidenceLevel;
    relaxPass: boolean;
    bm25Count: number;
    vectorCount: number;
    hydeCount?: number;
    cacheHit?: boolean;
    topHits: RetrieveHit[];
  };
  verification?: Verification;
  stages?: StageItem[];
  timingsMs?: {
    retrieve: number;
    generate: number;
    verify: number;
    total: number;
  };
  error?: string;
  streaming?: boolean;
}

interface PdfTargetState {
  docId: string;
  docName: string;
  isPdf: boolean;
  positions: ChunkPosition[];
  excerpt: string;
  headingPath: string[];
  imageUrl?: string | null;
  highlightLabel?: string;
  citationIndex?: number;
  verification?: CitationItem['verification'];
  supportScore?: number;
  focusTick: number;
}

const DEMO_PROMPTS = [
  'VX-204B 的额定功率和检查周期是多少？',
  '变频器过热时应如何排查？',
  'LOTO 检修前的安全步骤是什么？',
  '北美仓库的退货政策是什么？',
] as const;

// Collapsible layout toggles
const leftOpen = ref(true);
const rightOpen = ref(true);
const rightTab = ref<'pdf' | 'debug'>('pdf');

// Sessions & Docs
const sessions = ref<SessionSummary[]>([]);
const sessionSearch = ref('');
const activeSessionId = ref<string | null>(null);
const docs = ref<DocumentItem[]>([]);
const selectedDocIds = ref<string[]>([]);

// Chat options & pre-filters
const chatMode = ref<ChatMode>('basic');
const fastMode = ref(false);
const enableSemanticVerify = ref(false);
const glossaryOpen = ref(false);
const accessRole = ref('admin');
const departmentFilter = ref('all');
const headingKeywords = ref<string[]>([]);
const headingInput = ref('');
const bypassCache = ref(false);

// Conversation state
const messages = ref<ChatMessageItem[]>([]);
const input = ref('');
const streaming = ref(false);
const lastUserQuery = ref('');
const pageError = ref<string | null>(null);

// Active PDF trace target
const pdfTarget = ref<PdfTargetState | null>(null);

const bottomRef = ref<HTMLDivElement | null>(null);
let bootController: AbortController | null = null;
let streamController: AbortController | null = null;

const docMap = computed(() => new Map(docs.value.map((d) => [d.id, d])));
const indexedDocs = computed(() => docs.value.filter((d) => d.status === 'indexed'));
const archivedDocs = computed(() => docs.value.filter((d) => d.status === 'archived'));

const filteredSessions = computed(() => {
  const q = sessionSearch.value.trim().toLowerCase();
  if (!q) return sessions.value;
  return sessions.value.filter((s) => s.title.toLowerCase().includes(q));
});

const activeSession = computed(
  () => sessions.value.find((s) => s.sessionId === activeSessionId.value) ?? null,
);

const effectiveHeadingPath = computed(() => {
  const pending = parseHeadingKeywords(headingInput.value);
  if (pending.length === 0) return headingKeywords.value;
  return Array.from(new Set([...headingKeywords.value, ...pending]));
});

function commitHeadingInput(raw?: string) {
  const parsed = parseHeadingKeywords(raw ?? headingInput.value);
  if (parsed.length === 0) return;
  headingKeywords.value = Array.from(new Set([...headingKeywords.value, ...parsed]));
  headingInput.value = '';
}

function handleHeadingInputChange(event: Event) {
  const val = (event.target as HTMLInputElement).value;
  if (/[,，、]/.test(val)) {
    const parts = val.split(/[,，、]/);
    const trailing = parts.pop() ?? '';
    const completed = parts.map((p) => p.trim()).filter(Boolean);
    if (completed.length > 0) {
      headingKeywords.value = Array.from(new Set([...headingKeywords.value, ...completed]));
    }
    headingInput.value = trailing;
  } else {
    headingInput.value = val;
  }
}

function handleHeadingKeyDown(event: KeyboardEvent) {
  if (event.key === 'Enter' && !event.isComposing) {
    event.preventDefault();
    commitHeadingInput();
  } else if (event.key === 'Backspace' && !headingInput.value && headingKeywords.value.length > 0) {
    headingKeywords.value = headingKeywords.value.slice(0, -1);
  }
}

function removeHeadingKeyword(keyword: string) {
  headingKeywords.value = headingKeywords.value.filter((item) => item !== keyword);
}

function clearHeadingFilters() {
  headingKeywords.value = [];
  headingInput.value = '';
}

function focusCitation(citation: CitationItem, openRight: boolean) {
  const docMeta = docMap.value.get(citation.docId);
  const isPdf = docMeta
    ? docMeta.ext.toLowerCase() === 'pdf'
    : citation.docName.toLowerCase().endsWith('.pdf');
  if (openRight) {
    rightOpen.value = true;
    rightTab.value = 'pdf';
  }
  pdfTarget.value = {
    docId: citation.docId,
    docName: citation.docName,
    isPdf,
    positions: citation.positions,
    excerpt: citation.snippet,
    headingPath: citation.headingPath,
    imageUrl: citation.imageUrl,
    highlightLabel: `[${citation.index}]`,
    citationIndex: citation.index,
    verification: citation.verification,
    supportScore: citation.supportScore,
    focusTick: (pdfTarget.value?.focusTick ?? 0) + 1,
  };
}

function handleSelectCitation(citation: CitationItem) {
  focusCitation(citation, true);
}

function handleInspectDebugHit(hit: RetrieveHit) {
  const docMeta = docMap.value.get(hit.docId);
  const isPdf = docMeta
    ? docMeta.ext.toLowerCase() === 'pdf'
    : hit.docName.toLowerCase().endsWith('.pdf');
  rightOpen.value = true;
  rightTab.value = 'pdf';
  pdfTarget.value = {
    docId: hit.docId,
    docName: hit.docName,
    isPdf,
    positions: hit.positions,
    excerpt: hit.parentContent || hit.snippet,
    headingPath: hit.headingPath,
    highlightLabel: `Score ${hit.scores.final.toFixed(3)}`,
    focusTick: (pdfTarget.value?.focusTick ?? 0) + 1,
  };
}

async function loadSessionTurns(sessionId: string) {
  try {
    const detail = await getSession(sessionId);
    activeSessionId.value = detail.sessionId;
    messages.value = detail.turns.map((turn, idx) => ({
      id: `${detail.sessionId}-${idx}-${turn.at}`,
      role: turn.role,
      text: turn.text,
      at: turn.at,
      citations: turn.citations,
    }));
    const lastCit = detail.state.lastCitations?.[0];
    if (lastCit) {
      focusCitation(lastCit, false);
    }
    pageError.value = null;
  } catch (err) {
    pageError.value = err instanceof Error ? err.message : '加载会话历史失败';
  }
}

onMounted(() => {
  if (typeof window !== 'undefined' && window.innerWidth < 1024) {
    leftOpen.value = false;
    rightOpen.value = false;
  }

  bootController = new AbortController();
  const signal = bootController.signal;

  Promise.all([listSessions(signal), listDocuments(undefined, signal)])
    .then(async ([sessionRes, docRes]) => {
      if (signal.aborted) return;
      docs.value = docRes.items;
      sessions.value = sessionRes.items;

      const firstPdf =
        docRes.items.find((d) => d.status === 'indexed' && d.ext.toLowerCase() === 'pdf') ??
        docRes.items.find((d) => d.ext.toLowerCase() === 'pdf');
      if (firstPdf && !pdfTarget.value) {
        pdfTarget.value = {
          docId: firstPdf.id,
          docName: firstPdf.name,
          isPdf: true,
          positions: [],
          excerpt: '点击左侧对话中的引用角标（如 [1]）即可自动定位并高亮原页坐标区域。',
          headingPath: [],
          focusTick: 1,
        };
      }

      if (sessionRes.items.length > 0) {
        await loadSessionTurns(sessionRes.items[0].sessionId);
      } else {
        const created = await createSession({ title: '新档案问答' });
        if (signal.aborted) return;
        activeSessionId.value = created.sessionId;
        sessions.value = [
          {
            sessionId: created.sessionId,
            title: '新档案问答',
            updatedAt: created.createdAt,
            turnCount: 0,
          },
        ];
      }
    })
    .catch((err) => {
      if (signal.aborted) return;
      pageError.value = err instanceof Error ? err.message : '初始化问答工作台失败';
    });
});

onBeforeUnmount(() => {
  bootController?.abort();
  streamController?.abort();
});

watch(
  () => messages.value.length,
  async () => {
    await nextTick();
    bottomRef.value?.scrollIntoView({ behavior: 'smooth', block: 'end' });
  },
);

async function handleNewSession() {
  if (streaming.value) return;
  try {
    const created = await createSession({
      title: `档案问答 ${formatShortTime(Date.now())}`,
      docIds: selectedDocIds.value.length > 0 ? selectedDocIds.value : undefined,
    });
    activeSessionId.value = created.sessionId;
    messages.value = [];
    const { items } = await listSessions();
    sessions.value = items;
  } catch (err) {
    pageError.value = err instanceof Error ? err.message : '新建会话失败';
  }
}

async function handleDeleteSession(sessionId: string) {
  if (streaming.value) return;
  try {
    await deleteSession(sessionId);
    const { items } = await listSessions();
    sessions.value = items;
    if (activeSessionId.value === sessionId) {
      if (items.length > 0) {
        await loadSessionTurns(items[0].sessionId);
      } else {
        const created = await createSession({ title: '新档案问答' });
        activeSessionId.value = created.sessionId;
        messages.value = [];
        sessions.value = [
          {
            sessionId: created.sessionId,
            title: '新档案问答',
            updatedAt: created.createdAt,
            turnCount: 0,
          },
        ];
      }
    }
  } catch (err) {
    pageError.value = err instanceof Error ? err.message : '删除会话失败';
  }
}

function handleStopStreaming() {
  streamController?.abort();
  streamController = null;
  streaming.value = false;
  messages.value = messages.value.map((m) => (m.streaming ? { ...m, streaming: false } : m));
}

function toggleDocScope(docId: string) {
  if (selectedDocIds.value.includes(docId)) {
    selectedDocIds.value = selectedDocIds.value.filter((id) => id !== docId);
  } else {
    selectedDocIds.value = [...selectedDocIds.value, docId];
  }
}

function selectDeepMode() {
  chatMode.value = 'deep';
  fastMode.value = false;
}

async function handleSend(explicitQuestion?: string) {
  const question = (explicitQuestion ?? input.value).trim();
  if (!question || streaming.value) return;

  pageError.value = null;
  input.value = '';
  lastUserQuery.value = question;

  let targetSessionId = activeSessionId.value;
  if (!targetSessionId) {
    try {
      const created = await createSession({
        title: question.slice(0, 24),
        docIds: selectedDocIds.value.length > 0 ? selectedDocIds.value : undefined,
      });
      targetSessionId = created.sessionId;
      activeSessionId.value = created.sessionId;
    } catch (err) {
      pageError.value = err instanceof Error ? err.message : '创建会话失败';
      return;
    }
  }

  const now = Date.now();
  const userMsgId = `u-${now}`;
  const assistantMsgId = `a-${now}`;

  messages.value = [
    ...messages.value,
    { id: userMsgId, role: 'user', text: question, at: now },
    { id: assistantMsgId, role: 'assistant', text: '', at: now, streaming: true },
  ];

  const controller = new AbortController();
  streamController = controller;
  streaming.value = true;

  const applyEvent = (event: ChatEvent) => {
    messages.value = messages.value.map((msg) => {
      if (msg.id !== assistantMsgId) return msg;
      switch (event.type) {
        case 'meta':
          return {
            ...msg,
            meta: {
              route: event.route,
              resolvedQuery: event.resolvedQuery,
              termHits: event.termHits,
              hydeDoc: event.hydeDoc,
              hydeRollback: event.hydeRollback,
              cacheHit: event.cacheHit,
              appliedFilters: event.appliedFilters,
            },
          };
        case 'stage':
          return {
            ...msg,
            stages: [
              ...(msg.stages ?? []),
              {
                stage: event.stage,
                round: event.round,
                totalSlots: event.totalSlots,
                coveredSlots: event.coveredSlots,
                evidenceCount: event.evidenceCount,
                message: event.message,
                terminationReason: event.terminationReason,
                degraded: event.degraded,
              },
            ],
          };
        case 'retrieval':
          return {
            ...msg,
            retrieval: {
              evidenceLevel: event.evidenceLevel,
              relaxPass: event.relaxPass,
              bm25Count: event.bm25Count,
              vectorCount: event.vectorCount,
              hydeCount: event.hydeCount,
              cacheHit: event.cacheHit,
              topHits: event.topHits,
            },
          };
        case 'token':
          return { ...msg, text: msg.text + event.delta };
        case 'citations':
          return { ...msg, citations: event.items };
        case 'verification':
          return {
            ...msg,
            verification: {
              degradeLevel: event.degradeLevel,
              gates: event.gates,
              notice: event.notice,
            },
          };
        case 'error':
          return { ...msg, error: `${event.code}: ${event.message}`, streaming: false };
        case 'done':
          return { ...msg, timingsMs: event.timingsMs, streaming: false };
        default:
          return msg;
      }
    });

    if (event.type === 'citations' && event.items.length > 0) {
      const preferred = event.items.find((c) => c.positions.length > 0) ?? event.items[0];
      focusCitation(preferred, false);
    }
  };

  const activeHeadingPath = effectiveHeadingPath.value;
  if (headingInput.value.trim()) {
    headingKeywords.value = activeHeadingPath;
    headingInput.value = '';
  }

  try {
    await streamChat(
      {
        sessionId: targetSessionId,
        question,
        docIds: selectedDocIds.value.length > 0 ? selectedDocIds.value : undefined,
        mode: chatMode.value === 'deep' ? 'deep' : undefined,
        fastMode: chatMode.value === 'deep' ? false : fastMode.value,
        enableSemanticVerify: enableSemanticVerify.value,
        accessRole: accessRole.value,
        department: departmentFilter.value === 'all' ? undefined : departmentFilter.value,
        headingPath: activeHeadingPath.length > 0 ? activeHeadingPath : undefined,
        bypassCache: bypassCache.value,
      },
      { onEvent: applyEvent, signal: controller.signal },
    );
  } catch (err) {
    if (!controller.signal.aborted) {
      const message =
        err instanceof ApiClientError
          ? `${err.code}: ${err.message}`
          : err instanceof Error
            ? err.message
            : '流式问答中断';
      messages.value = messages.value.map((m) =>
        m.id === assistantMsgId ? { ...m, error: message, streaming: false } : m,
      );
    }
  } finally {
    if (streamController === controller) {
      streamController = null;
    }
    streaming.value = false;
    messages.value = messages.value.map((m) =>
      m.id === assistantMsgId ? { ...m, streaming: false } : m,
    );
    listSessions()
      .then(({ items }) => {
        sessions.value = items;
      })
      .catch(() => undefined);
  }
}

function handleComposerKeyDown(event: KeyboardEvent) {
  if (event.key === 'Enter' && !event.shiftKey && !event.isComposing) {
    event.preventDefault();
    void handleSend();
  }
}

function hasMetaFilters(filters?: RetrievalFilters): boolean {
  if (!filters) return false;
  return Boolean(
    filters.accessRole ||
      filters.department ||
      (filters.headingPath && filters.headingPath.length > 0),
  );
}
</script>

<template>
  <div class="relative flex h-[calc(100vh-52px)] min-h-[560px] overflow-hidden bg-[var(--surface-canvas)]">
    <!-- Narrow-screen drawer backdrop -->
    <div
      v-if="leftOpen || rightOpen"
      class="fixed inset-0 top-[52px] z-20 bg-slate-950/25 backdrop-blur-[1px] lg:hidden"
      aria-hidden="true"
      @click="
        leftOpen = false;
        rightOpen = false;
      "
    />

    <!-- Left collapsible rail: Sessions + Scope + Options -->
    <aside
      v-if="leftOpen"
      class="fixed inset-y-0 left-0 top-[52px] z-30 flex w-[272px] shrink-0 flex-col border-r border-[var(--rule-hairline)] bg-[var(--surface-panel)] shadow-xl lg:static lg:z-auto lg:w-64 lg:shadow-none xl:w-[272px]"
    >
      <!-- Sessions Header -->
      <div class="flex items-center justify-between gap-2 border-b border-[var(--rule-hairline)] px-3.5 py-2.5">
        <div class="flex items-center gap-2">
          <span class="text-[12.5px] font-semibold text-[var(--ink-primary)]">历史会话</span>
          <span class="font-mono-data rounded-full bg-[var(--surface-recessed)] px-1.5 py-0.5 text-[10px] font-medium text-[var(--ink-secondary)]">
            {{ sessions.length }}
          </span>
        </div>
        <div class="flex items-center gap-1">
          <button
            type="button"
            :disabled="streaming"
            class="inline-flex items-center gap-1 rounded-lg bg-[var(--accent-primary)] px-2.5 py-1 text-[11.5px] font-medium text-white shadow-xs transition-colors hover:bg-[var(--accent-primary-hover)] disabled:opacity-45"
            @click="handleNewSession"
          >
            <AppIcon name="plus" :size="12" />
            新建
          </button>
          <button
            type="button"
            aria-label="收起左侧栏"
            class="rounded-lg p-1 text-[var(--ink-tertiary)] hover:bg-[var(--surface-hover)] hover:text-[var(--ink-primary)] lg:hidden"
            @click="leftOpen = false"
          >
            <AppIcon name="close" :size="14" />
          </button>
        </div>
      </div>

      <!-- Session search -->
      <div v-if="sessions.length > 3" class="border-b border-[var(--rule-hairline)] px-2.5 py-2">
        <div class="relative">
          <AppIcon
            name="search"
            :size="12"
            class="pointer-events-none absolute left-2.5 top-1/2 -translate-y-1/2 text-[var(--ink-tertiary)]"
          />
          <input
            v-model="sessionSearch"
            type="search"
            placeholder="搜索会话标题…"
            aria-label="搜索历史会话"
            class="w-full rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] py-1 pl-7 pr-2.5 text-[11.5px] text-[var(--ink-primary)] placeholder:text-[var(--ink-tertiary)] focus:border-[var(--accent-primary)] focus:bg-[var(--surface-panel)] focus:outline-none"
          />
        </div>
      </div>

      <!-- Sessions list -->
      <div class="archival-scroll max-h-56 overflow-y-auto border-b border-[var(--rule-hairline)] p-2">
        <p
          v-if="filteredSessions.length === 0"
          class="px-2 py-5 text-center text-[11.5px] text-[var(--ink-tertiary)]"
        >
          {{ sessionSearch.trim() ? '无匹配会话' : '暂无历史会话' }}
        </p>
        <ul v-else class="space-y-1">
          <li
            v-for="s in filteredSessions"
            :key="s.sessionId"
            :class="[
              'group flex items-center justify-between rounded-lg px-2.5 py-2 text-[12px] transition-colors',
              s.sessionId === activeSessionId
                ? 'bg-[var(--accent-primary-soft)] font-medium text-[var(--accent-primary)] ring-1 ring-[var(--accent-primary-border)]'
                : 'text-[var(--ink-secondary)] hover:bg-[var(--surface-hover)] hover:text-[var(--ink-primary)]',
            ]"
          >
            <button
              type="button"
              class="flex min-w-0 flex-1 items-start gap-2 text-left"
              @click="loadSessionTurns(s.sessionId)"
            >
              <AppIcon
                name="chat"
                :size="13"
                :class="[
                  'mt-0.5 shrink-0',
                  s.sessionId === activeSessionId
                    ? 'text-[var(--accent-primary)]'
                    : 'text-[var(--ink-tertiary)]',
                ]"
              />
              <span class="min-w-0 flex-1">
                <span class="block truncate">{{ s.title }}</span>
                <span
                  :class="[
                    'font-mono-data mt-0.5 block text-[10px]',
                    s.sessionId === activeSessionId
                      ? 'text-[var(--accent-primary)]/75'
                      : 'text-[var(--ink-tertiary)]',
                  ]"
                >
                  {{ s.turnCount }} 轮 · {{ formatShortTime(s.updatedAt) }}
                </span>
              </span>
            </button>
            <button
              type="button"
              :aria-label="`删除会话 ${s.title}`"
              class="ml-1 rounded-md p-1 text-[var(--ink-tertiary)] opacity-0 transition-opacity hover:bg-[var(--status-danger-bg)] hover:text-[var(--status-danger)] focus:opacity-100 group-hover:opacity-100"
              @click="handleDeleteSession(s.sessionId)"
            >
              <AppIcon name="trash" :size="12" />
            </button>
          </li>
        </ul>
      </div>

      <!-- Document scope filter -->
      <div class="archival-scroll min-h-0 flex-1 overflow-y-auto border-b border-[var(--rule-hairline)] p-3">
        <div class="mb-2 flex items-center justify-between">
          <span class="inline-flex items-center gap-1.5 text-[11.5px] font-semibold text-[var(--ink-primary)]">
            <AppIcon name="database" :size="12" class="text-[var(--ink-tertiary)]" />
            限定检索文档
          </span>
          <button
            v-if="selectedDocIds.length > 0"
            type="button"
            class="text-[10.5px] font-medium text-[var(--accent-primary)] hover:underline"
            @click="selectedDocIds = []"
          >
            重置全部
          </button>
          <span v-else class="text-[10px] text-[var(--ink-tertiary)]">默认已入库</span>
        </div>

        <div class="space-y-1.5">
          <p
            v-if="indexedDocs.length === 0 && archivedDocs.length === 0"
            class="py-3 text-center text-[11px] text-[var(--ink-tertiary)]"
          >
            暂无已入库文档
          </p>

          <label
            v-for="d in indexedDocs"
            :key="d.id"
            :class="[
              'flex cursor-pointer items-start gap-2 rounded-lg border px-2.5 py-2 text-[11px] transition-colors',
              selectedDocIds.includes(d.id)
                ? 'border-[var(--accent-primary-border)] bg-[var(--accent-primary-soft)]/70'
                : 'border-[var(--rule-hairline)] bg-[var(--surface-subtle)] hover:border-[var(--rule-strong)] hover:bg-[var(--surface-panel)]',
            ]"
          >
            <input
              type="checkbox"
              :checked="selectedDocIds.includes(d.id)"
              class="mt-0.5 accent-[var(--accent-primary)]"
              @change="toggleDocScope(d.id)"
            />
            <span class="min-w-0 flex-1">
              <span class="flex items-center gap-1">
                <span class="min-w-0 flex-1 truncate font-medium text-[var(--ink-primary)]">
                  {{ d.name }}
                </span>
                <span class="font-mono-data shrink-0 rounded bg-[var(--surface-recessed)] px-1 py-0 text-[9.5px] leading-tight text-[var(--ink-secondary)]">
                  v{{ d.version }}
                </span>
              </span>
              <span class="font-mono-data mt-0.5 block text-[10px] text-[var(--ink-tertiary)]">
                {{ d.ext.toUpperCase() }} · {{ d.chunkCount }} 块 ·
                {{ normalizeDocDepartment(d.department)
                }}{{
                  normalizeDocRoles(d.accessRoles).includes('all')
                    ? ''
                    : ` · ${normalizeDocRoles(d.accessRoles).join(',')}`
                }}
              </span>
            </span>
          </label>

          <div
            v-if="archivedDocs.length > 0"
            class="mt-2.5 space-y-1.5 border-t border-[var(--rule-hairline)] pt-2"
          >
            <div class="flex items-center justify-between text-[10px] text-[var(--ink-tertiary)]">
              <span>已归档版本（勾选可显式检索）</span>
              <span class="font-mono-data">{{ archivedDocs.length }}</span>
            </div>
            <label
              v-for="d in archivedDocs"
              :key="d.id"
              :class="[
                'flex cursor-pointer items-start gap-2 rounded-lg border px-2.5 py-2 text-[11px] transition-colors',
                selectedDocIds.includes(d.id)
                  ? 'border-[var(--accent-primary-border)] bg-[var(--accent-primary-soft)]/70'
                  : 'border-[var(--rule-hairline)] bg-[var(--surface-subtle)]/70 opacity-80 hover:border-[var(--rule-strong)] hover:opacity-100',
              ]"
            >
              <input
                type="checkbox"
                :checked="selectedDocIds.includes(d.id)"
                class="mt-0.5 accent-[var(--accent-primary)]"
                @change="toggleDocScope(d.id)"
              />
              <span class="min-w-0 flex-1">
                <span class="flex items-center gap-1">
                  <span class="min-w-0 flex-1 truncate font-medium text-[var(--ink-secondary)]">
                    {{ d.name }}
                  </span>
                  <span class="font-mono-data shrink-0 rounded bg-[var(--surface-recessed)] px-1 py-0 text-[9.5px] leading-tight text-[var(--ink-secondary)]">
                    v{{ d.version }}
                  </span>
                  <span class="shrink-0 rounded bg-[var(--surface-recessed)] px-1 py-0 text-[9.5px] leading-tight text-[var(--ink-tertiary)]">
                    {{ DOCUMENT_STATUS_META.archived.label }}
                  </span>
                </span>
                <span class="font-mono-data mt-0.5 block text-[10px] text-[var(--ink-tertiary)]">
                  {{ d.ext.toUpperCase() }} · {{ d.chunkCount }} 块 ·
                  {{ normalizeDocDepartment(d.department)
                  }}{{
                    normalizeDocRoles(d.accessRoles).includes('all')
                      ? ''
                      : ` · ${normalizeDocRoles(d.accessRoles).join(',')}`
                  }}
                </span>
              </span>
            </label>
          </div>
        </div>
      </div>

      <!-- Switches & Glossary button -->
      <div class="space-y-2.5 bg-[var(--surface-subtle)] p-3 text-[11.5px]">
        <div>
          <span class="mb-1.5 block text-[11px] font-semibold text-[var(--ink-secondary)]">
            问答检索模式
          </span>
          <div class="grid grid-cols-2 gap-1 rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-recessed)] p-0.5">
            <button
              type="button"
              :disabled="streaming"
              :aria-pressed="chatMode === 'basic'"
              :class="[
                'rounded-md px-2 py-1 text-[11px] font-medium transition-all',
                chatMode === 'basic'
                  ? 'bg-[var(--surface-panel)] text-[var(--ink-primary)] shadow-xs'
                  : 'text-[var(--ink-secondary)] hover:text-[var(--ink-primary)]',
              ]"
              @click="chatMode = 'basic'"
            >
              基础检索
            </button>
            <button
              type="button"
              :disabled="streaming"
              :aria-pressed="chatMode === 'deep'"
              :class="[
                'inline-flex items-center justify-center gap-1 rounded-md px-2 py-1 text-[11px] font-medium transition-all',
                chatMode === 'deep'
                  ? 'bg-[var(--accent-primary)] text-white shadow-xs'
                  : 'text-[var(--ink-secondary)] hover:text-[var(--ink-primary)]',
              ]"
              @click="selectDeepMode"
            >
              <AppIcon name="sparkles" :size="11" />
              深度思考
            </button>
          </div>
          <p v-if="chatMode === 'deep'" class="mt-1.5 text-[10px] leading-snug text-[var(--ink-tertiary)]">
            Agentic 规划 → 预检索 → 槽位调研 → 草稿 → SCA → 条件改写 → 核验回答
          </p>
        </div>

        <div class="space-y-1.5 pt-0.5">
          <label
            :class="[
              'flex items-center justify-between',
              chatMode === 'deep' ? 'cursor-not-allowed opacity-50' : 'cursor-pointer',
            ]"
            :title="chatMode === 'deep' ? '深度思考模式不可与 fastMode 同时启用' : undefined"
          >
            <span class="text-[var(--ink-secondary)]">快速模式（fastMode）</span>
            <input
              type="checkbox"
              :checked="chatMode === 'deep' ? false : fastMode"
              :disabled="chatMode === 'deep'"
              class="h-3.5 w-3.5 accent-[var(--accent-primary)]"
              @change="fastMode = ($event.target as HTMLInputElement).checked"
            />
          </label>
          <label class="flex cursor-pointer items-center justify-between">
            <span class="text-[var(--ink-secondary)]">G4 语义核验（Semantic）</span>
            <input
              v-model="enableSemanticVerify"
              type="checkbox"
              class="h-3.5 w-3.5 accent-[var(--accent-primary)]"
            />
          </label>
        </div>

        <button
          type="button"
          class="flex w-full items-center justify-center gap-1.5 rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-panel)] py-1.5 text-[12px] font-medium text-[var(--ink-primary)] shadow-2xs transition-colors hover:border-[var(--accent-primary-border)] hover:bg-[var(--accent-primary-soft)]/50 hover:text-[var(--accent-primary)]"
          @click="glossaryOpen = true"
        >
          <AppIcon name="book" :size="13" />
          领域术语库
        </button>
      </div>
    </aside>

    <!-- Center column: Multi-turn SSE conversation -->
    <section class="flex min-h-0 min-w-0 flex-1 flex-col">
      <!-- Sub-header -->
      <div class="flex items-center justify-between gap-2 border-b border-[var(--rule-hairline)] bg-[var(--surface-panel)] px-3.5 py-2">
        <div class="flex min-w-0 items-center gap-2">
          <button
            type="button"
            aria-label="切换左侧会话栏"
            :class="[
              'rounded-lg border p-1.5 transition-colors',
              leftOpen
                ? 'border-[var(--accent-primary-border)] bg-[var(--accent-primary-soft)] text-[var(--accent-primary)]'
                : 'border-[var(--rule-hairline)] bg-[var(--surface-subtle)] text-[var(--ink-secondary)] hover:border-[var(--rule-strong)] hover:text-[var(--ink-primary)]',
            ]"
            @click="leftOpen = !leftOpen"
          >
            <AppIcon name="panel-left" :size="14" />
          </button>
          <div class="min-w-0">
            <h1 class="font-editorial truncate text-[14.5px] font-semibold text-[var(--ink-primary)]">
              {{ activeSession?.title || '溯源问答工作区' }}
            </h1>
          </div>
          <ArchivalBadge v-if="selectedDocIds.length > 0" tone="accent" mono class="shrink-0">
            限定 {{ selectedDocIds.length }} 份文档
          </ArchivalBadge>
        </div>

        <button
          type="button"
          aria-label="切换右侧溯源与调试栏"
          :class="[
            'inline-flex shrink-0 items-center gap-1.5 rounded-lg border px-2.5 py-1.5 text-[11.5px] font-medium transition-colors',
            rightOpen
              ? 'border-[var(--accent-primary-border)] bg-[var(--accent-primary-soft)] text-[var(--accent-primary)]'
              : 'border-[var(--rule-hairline)] bg-[var(--surface-subtle)] text-[var(--ink-secondary)] hover:border-[var(--rule-strong)] hover:text-[var(--ink-primary)]',
          ]"
          @click="rightOpen = !rightOpen"
        >
          <AppIcon name="panel-right" :size="14" />
          <span class="hidden sm:inline">{{ rightOpen ? '收起右栏' : '展开溯源/调试' }}</span>
        </button>
      </div>

      <!-- Pre-retrieval ACL / Department / HeadingPath / Cache filter bar -->
      <div class="flex flex-wrap items-center gap-x-3 gap-y-2 border-b border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-3.5 py-2 text-[11.5px]">
        <!-- Current role selector -->
        <div class="flex items-center gap-1.5">
          <span class="inline-flex items-center gap-1 font-medium text-[var(--ink-secondary)]">
            <AppIcon
              name="shield"
              :size="12"
              :class="accessRole !== 'admin' ? 'text-[var(--accent-primary)]' : 'text-[var(--ink-tertiary)]'"
            />
            角色
          </span>
          <div class="inline-flex rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-recessed)]/75 p-0.5">
            <button
              v-for="opt in QUERY_ROLE_OPTIONS"
              :key="opt.value"
              type="button"
              :aria-pressed="accessRole === opt.value"
              :title="opt.label"
              :class="[
                'font-mono-data rounded-md px-2 py-0.5 text-[11px] transition-all',
                accessRole === opt.value
                  ? opt.value === 'admin'
                    ? 'bg-[var(--surface-panel)] font-semibold text-[var(--ink-primary)] shadow-2xs'
                    : 'bg-[var(--accent-primary)] font-semibold text-white shadow-2xs'
                  : 'text-[var(--ink-secondary)] hover:text-[var(--ink-primary)]',
              ]"
              @click="accessRole = opt.value"
            >
              {{ opt.shortLabel }}
            </button>
          </div>
        </div>

        <!-- Department filter -->
        <div class="flex items-center gap-1.5">
          <label for="chat-department-filter" class="font-medium text-[var(--ink-secondary)]">
            部门
          </label>
          <select
            id="chat-department-filter"
            v-model="departmentFilter"
            class="font-mono-data rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-panel)] px-2 py-1 text-[11px] text-[var(--ink-primary)] focus:border-[var(--accent-primary)] focus:outline-none"
          >
            <option value="all">全部（all）</option>
            <option v-for="dept in DEPARTMENT_OPTIONS" :key="dept.value" :value="dept.value">
              {{ dept.label }}
            </option>
          </select>
        </div>

        <!-- HeadingPath keyword filter -->
        <div class="flex min-w-[200px] flex-1 flex-wrap items-center gap-1.5">
          <label for="chat-heading-filter" class="shrink-0 font-medium text-[var(--ink-secondary)]">
            章节
          </label>
          <div class="flex min-w-[160px] flex-1 flex-wrap items-center gap-1 rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-panel)] px-2 py-0.5 focus-within:border-[var(--accent-primary)] focus-within:ring-2 focus-within:ring-[var(--accent-primary)]/12">
            <span
              v-for="kw in headingKeywords"
              :key="kw"
              class="font-mono-data inline-flex items-center gap-1 rounded-full border border-[var(--accent-primary-border)] bg-[var(--accent-primary-soft)] px-2 py-0.5 text-[10.5px] font-medium text-[var(--accent-primary)]"
            >
              <span>§{{ kw }}</span>
              <button
                type="button"
                :aria-label="`移除章节过滤 ${kw}`"
                class="hover:text-[var(--ink-primary)]"
                @click="removeHeadingKeyword(kw)"
              >
                <AppIcon name="close" :size="10" />
              </button>
            </span>
            <input
              id="chat-heading-filter"
              :value="headingInput"
              type="text"
              :placeholder="
                headingKeywords.length > 0
                  ? '继续添加章节关键词…'
                  : 'headingPath 关键词（回车或逗号分隔）'
              "
              class="min-w-[120px] flex-1 bg-transparent py-0.5 text-[11px] text-[var(--ink-primary)] placeholder:text-[var(--ink-tertiary)] focus:outline-none"
              @input="handleHeadingInputChange"
              @keydown="handleHeadingKeyDown"
              @blur="headingInput.trim() && commitHeadingInput()"
            />
            <button
              v-if="headingKeywords.length > 0 || headingInput"
              type="button"
              class="shrink-0 text-[10.5px] text-[var(--ink-tertiary)] hover:text-[var(--status-danger)]"
              @click="clearHeadingFilters"
            >
              清除
            </button>
          </div>
        </div>

        <!-- Bypass cache toggle -->
        <label
          :class="[
            'flex shrink-0 cursor-pointer items-center gap-1.5 rounded-lg border px-2.5 py-1 text-[11px] transition-colors',
            bypassCache
              ? 'border-[var(--status-warn-border)] bg-[var(--status-warn-bg)] font-medium text-[var(--status-warn)]'
              : 'border-[var(--rule-hairline)] bg-[var(--surface-panel)] text-[var(--ink-secondary)] hover:border-[var(--rule-strong)]',
          ]"
        >
          <input
            v-model="bypassCache"
            type="checkbox"
            class="h-3.5 w-3.5 accent-[var(--accent-primary)]"
          />
          <span>跳过缓存</span>
        </label>
      </div>

      <div
        v-if="pageError"
        class="flex items-center justify-between border-b border-[var(--status-danger-border)] bg-[var(--status-danger-bg)] px-4 py-2 text-[12px] text-[var(--status-danger)]"
      >
        <span class="flex items-center gap-1.5">
          <AppIcon name="alert" :size="14" />
          {{ pageError }}
        </span>
        <button type="button" class="underline" @click="pageError = null">关闭</button>
      </div>

      <!-- Messages scroll area -->
      <div class="archival-scroll min-h-0 flex-1 overflow-y-auto px-4 py-5 lg:px-6">
        <div
          v-if="messages.length === 0"
          class="kb-hero-wash mx-auto flex min-h-full max-w-2xl flex-col justify-center rounded-2xl border border-[var(--rule-hairline)]/70 bg-[var(--surface-panel)]/85 px-6 py-10 shadow-[var(--shadow-card)] sm:px-8"
        >
          <div class="flex items-center gap-3">
            <span class="flex h-10 w-10 items-center justify-center rounded-xl bg-gradient-to-br from-[#4f46e5] to-[#6d28d9] text-white shadow-[0_4px_12px_rgba(79,70,229,0.28)]">
              <AppIcon name="archive" :size="18" />
            </span>
            <div>
              <h2 class="font-editorial text-xl font-semibold text-[var(--ink-primary)]">
                开始可验证的文档溯源提问
              </h2>
              <p class="font-mono-data text-[11px] text-[var(--ink-tertiary)]">
                意图路由 · 术语改写 · ES + Milvus 双路召回 · G1–G4 幻觉核验
              </p>
            </div>
          </div>
          <p class="mt-3.5 text-[13px] leading-relaxed text-[var(--ink-secondary)]">
            每次回答均附带可核验的证据来源与闸门状态。点击回答中的编号引用（如 [1]）即可在右侧原 PDF 中自动翻页并高亮精确坐标区域。
          </p>

          <div class="mt-6">
            <p class="mb-2.5 text-[11.5px] font-semibold text-[var(--ink-tertiary)]">
              示例提问（点击立即发起检索）
            </p>
            <div class="grid grid-cols-1 gap-2.5 sm:grid-cols-2">
              <button
                v-for="prompt in DEMO_PROMPTS"
                :key="prompt"
                type="button"
                class="group flex items-start justify-between gap-2 rounded-xl border border-[var(--rule-hairline)] bg-[var(--surface-panel)] px-3.5 py-3 text-left text-[12.5px] font-medium text-[var(--ink-primary)] shadow-2xs transition-all hover:border-[var(--accent-primary-border)] hover:bg-[var(--accent-primary-soft)]/50 hover:text-[var(--accent-primary)]"
                @click="handleSend(prompt)"
              >
                <span class="leading-snug">{{ prompt }}</span>
                <AppIcon
                  name="arrow-right"
                  :size="14"
                  class="mt-0.5 shrink-0 text-[var(--ink-tertiary)] transition-transform group-hover:translate-x-0.5 group-hover:text-[var(--accent-primary)]"
                />
              </button>
            </div>
          </div>
        </div>

        <div v-else class="mx-auto max-w-3xl space-y-5">
          <template v-for="msg in messages" :key="msg.id">
            <div v-if="msg.role === 'user'" class="flex justify-end">
              <div class="max-w-[82%] rounded-2xl rounded-tr-sm bg-[var(--accent-primary)] px-4 py-2.5 text-[13.5px] leading-relaxed text-white shadow-[0_2px_8px_rgba(79,70,229,0.22)]">
                {{ msg.text }}
              </div>
            </div>

            <article
              v-else
              class="rounded-2xl border border-[var(--rule-hairline)] bg-[var(--surface-panel)] p-4 shadow-[var(--shadow-card)] sm:p-5"
            >
              <!-- Agentic RAG stage progress timeline (deep mode) -->
              <div
                v-if="msg.stages && msg.stages.length > 0"
                class="mb-3.5 rounded-xl border border-[var(--accent-primary-border)]/70 bg-[var(--accent-primary-soft)]/35 px-3.5 py-2.5 text-[11px]"
              >
                <div class="mb-2 flex items-center justify-between gap-2">
                  <span class="inline-flex items-center gap-1.5 font-semibold text-[var(--accent-primary)]">
                    <AppIcon name="sparkles" :size="12" />
                    Agentic 深度查证轨迹
                  </span>
                  <span class="font-mono-data text-[10px] text-[var(--ink-tertiary)]">
                    共 {{ msg.stages.length }} 步{{
                      msg.stages[msg.stages.length - 1]?.terminationReason
                        ? ` · ${msg.stages[msg.stages.length - 1].terminationReason}`
                        : ''
                    }}
                  </span>
                </div>
                <div class="flex flex-wrap items-center gap-1.5">
                  <ArchivalBadge
                    v-for="(st, sIdx) in msg.stages"
                    :key="`${msg.id}-st-${sIdx}`"
                    :tone="
                      st.degraded
                        ? 'warn'
                        : st.stage === 'answer'
                          ? 'success'
                          : st.stage === 'rewrite'
                            ? 'accent'
                            : 'info'
                    "
                    mono
                    :title="st.message"
                  >
                    {{ AGENTIC_STAGE_LABEL[st.stage] ?? st.stage
                    }}{{ st.round > 0 ? ` R${st.round}` : ''
                    }}{{
                      (st.totalSlots ?? 0) > 0
                        ? ` (${st.coveredSlots ?? 0}/${st.totalSlots}槽 · ${st.evidenceCount ?? 0}证)`
                        : ''
                    }}
                  </ArchivalBadge>
                </div>
                <p
                  v-if="msg.stages[msg.stages.length - 1]?.message"
                  class="mt-1.5 text-[10.5px] text-[var(--ink-secondary)]"
                >
                  {{ msg.stages[msg.stages.length - 1].message }}
                </p>
              </div>

              <!-- Meta strip -->
              <div
                v-if="msg.meta"
                class="mb-3 space-y-1.5 border-b border-[var(--rule-hairline)] pb-3 text-[11px]"
              >
                <div class="flex flex-wrap items-center gap-1.5">
                  <ArchivalBadge tone="info" mono>{{ msg.meta.route.intent }}</ArchivalBadge>
                  <ArchivalBadge tone="neutral" mono>{{ msg.meta.route.complexity }}</ArchivalBadge>
                  <ArchivalBadge v-if="msg.meta.cacheHit || msg.retrieval?.cacheHit" tone="success" mono>
                    <AppIcon name="zap" :size="11" />
                    缓存命中
                  </ArchivalBadge>
                  <ArchivalBadge v-if="msg.meta.hydeDoc" tone="accent" mono>
                    HyDE{{
                      msg.retrieval?.hydeCount !== undefined ? ` ${msg.retrieval.hydeCount}` : ''
                    }}
                  </ArchivalBadge>
                  <ArchivalBadge v-if="msg.meta.hydeRollback" tone="warn" mono>
                    HyDE 回退
                  </ArchivalBadge>
                  <ArchivalBadge
                    v-if="msg.retrieval"
                    :tone="
                      msg.retrieval.evidenceLevel === 'normal'
                        ? 'success'
                        : msg.retrieval.evidenceLevel === 'weak'
                          ? 'warn'
                          : 'danger'
                    "
                    mono
                  >
                    证据:{{ msg.retrieval.evidenceLevel }} · BM25 {{ msg.retrieval.bm25Count }} /
                    Vec {{ msg.retrieval.vectorCount
                    }}{{
                      msg.retrieval.hydeCount !== undefined &&
                      (msg.retrieval.hydeCount > 0 || Boolean(msg.meta.hydeDoc))
                        ? ` / HyDE ${msg.retrieval.hydeCount}`
                        : ''
                    }}
                  </ArchivalBadge>
                  <ArchivalBadge v-if="msg.retrieval?.relaxPass" tone="warn" mono>
                    放宽重试
                  </ArchivalBadge>
                </div>

                <div
                  v-if="hasMetaFilters(msg.meta.appliedFilters)"
                  class="flex flex-wrap items-center gap-1.5"
                >
                  <span class="text-[var(--ink-tertiary)]">前置过滤：</span>
                  <ArchivalBadge v-if="msg.meta.appliedFilters?.accessRole" tone="accent" mono>
                    角色:{{
                      ROLE_SHORT_LABEL[msg.meta.appliedFilters.accessRole] ??
                      msg.meta.appliedFilters.accessRole
                    }}({{ msg.meta.appliedFilters.accessRole }})
                  </ArchivalBadge>
                  <ArchivalBadge v-if="msg.meta.appliedFilters?.department" tone="info" mono>
                    部门:{{
                      DEPARTMENT_SHORT_LABEL[msg.meta.appliedFilters.department] ??
                      msg.meta.appliedFilters.department
                    }}({{ msg.meta.appliedFilters.department }})
                  </ArchivalBadge>
                  <ArchivalBadge v-if="msg.meta.appliedFilters?.headingPath?.length" tone="neutral" mono>
                    章节:{{ msg.meta.appliedFilters.headingPath.join(' / ') }}
                  </ArchivalBadge>
                </div>

                <p v-if="msg.meta.resolvedQuery" class="text-[var(--ink-secondary)]">
                  <span class="text-[var(--ink-tertiary)]">指代消解：</span>
                  {{ msg.meta.resolvedQuery }}
                </p>

                <div v-if="msg.meta.termHits.length > 0" class="flex flex-wrap items-center gap-2">
                  <span class="text-[var(--ink-tertiary)]">术语命中：</span>
                  <span
                    v-for="(th, i) in msg.meta.termHits"
                    :key="`${th.term}-${i}`"
                    :title="`${th.term}：${th.definition}`"
                    class="cursor-help border-b border-dashed border-[var(--accent-primary)] text-[var(--ink-primary)]"
                  >
                    {{ th.surface }}（{{ th.term }}）
                  </span>
                </div>
              </div>

              <!-- Verification G1-G4 bar -->
              <div v-if="msg.verification" class="mb-3 space-y-1.5">
                <div class="flex flex-wrap items-center gap-1.5">
                  <span class="text-[11px] font-semibold text-[var(--ink-secondary)]">核验闸门</span>
                  <GateBadge label="G1检索" :result="msg.verification.gates.g1Retrieval" />
                  <GateBadge label="G2引用" :result="msg.verification.gates.g2Citation" />
                  <GateBadge label="G3字面" :result="msg.verification.gates.g3StringMatch" />
                  <GateBadge label="G4语义" :result="msg.verification.gates.g4Semantic" />
                  <ArchivalBadge
                    :tone="
                      msg.verification.degradeLevel === 'normal'
                        ? 'success'
                        : msg.verification.degradeLevel === 'refused'
                          ? 'danger'
                          : 'warn'
                    "
                    mono
                  >
                    {{ msg.verification.degradeLevel }}
                  </ArchivalBadge>
                </div>

                <div
                  v-if="msg.verification.notice"
                  class="flex items-start gap-2 rounded-lg border border-[var(--status-warn-border)] bg-[var(--status-warn-bg)] px-3 py-2 text-[12px] text-[var(--status-warn)]"
                >
                  <AppIcon name="alert" :size="14" class="mt-0.5 shrink-0" />
                  <span>{{ msg.verification.notice }}</span>
                </div>
              </div>

              <!-- Answer prose with clickable [n] citations -->
              <CitationText
                v-if="msg.text"
                :text="msg.text"
                :citations="msg.citations"
                :term-hits="msg.meta?.termHits"
                :active-citation-index="pdfTarget?.citationIndex ?? null"
                @select-citation="handleSelectCitation"
              />
              <div
                v-else-if="msg.streaming"
                class="flex items-center gap-2 py-1 text-[12.5px] text-[var(--ink-tertiary)]"
              >
                <span class="h-2 w-2 animate-pulse rounded-full bg-[var(--accent-primary)]" />
                <span class="font-mono-data">正在检索证据并流式生成回答…</span>
              </div>

              <div
                v-if="msg.error"
                class="mt-3 rounded-lg border border-[var(--status-danger-border)] bg-[var(--status-danger-bg)] px-3 py-2 text-[12px] text-[var(--status-danger)]"
              >
                {{ msg.error }}
              </div>

              <!-- Citation dossier cards -->
              <div
                v-if="msg.citations && msg.citations.length > 0"
                class="mt-4 border-t border-[var(--rule-hairline)] pt-3.5"
              >
                <p class="mb-2.5 flex items-center gap-1.5 text-[11.5px] font-semibold text-[var(--ink-secondary)]">
                  <AppIcon name="document" :size="12" class="text-[var(--accent-primary)]" />
                  引用证据清单（点击在右侧定位 PDF 高亮）
                </p>
                <div class="grid grid-cols-1 gap-2 sm:grid-cols-2">
                  <button
                    v-for="cit in msg.citations"
                    :key="`${msg.id}-cit-${cit.index}`"
                    type="button"
                    :class="[
                      'group flex flex-col rounded-xl border p-3 text-left transition-all',
                      pdfTarget?.docId === cit.docId && pdfTarget?.citationIndex === cit.index
                        ? 'border-[var(--accent-primary)] bg-[var(--accent-primary-soft)]/55 ring-1 ring-[var(--accent-primary)]/20'
                        : 'border-[var(--rule-hairline)] bg-[var(--surface-subtle)] hover:border-[var(--accent-primary-border)] hover:bg-[var(--surface-panel)]',
                    ]"
                    @click="handleSelectCitation(cit)"
                  >
                    <div class="flex w-full items-center justify-between gap-1.5">
                      <span class="flex min-w-0 items-center gap-1.5">
                        <span
                          :class="[
                            'font-mono-data shrink-0 rounded-md px-1.5 py-0.5 text-[10px] font-semibold',
                            pdfTarget?.docId === cit.docId && pdfTarget?.citationIndex === cit.index
                              ? 'bg-[var(--accent-primary)] text-white'
                              : 'bg-[var(--ink-primary)] text-white',
                          ]"
                        >
                          [{{ cit.index }}]
                        </span>
                        <span class="truncate text-[11.5px] font-semibold text-[var(--ink-primary)]">
                          {{ cit.docName }}
                        </span>
                        <span
                          v-if="cit.docVersion != null"
                          class="font-mono-data shrink-0 rounded bg-[var(--surface-recessed)] px-1 py-0 text-[10px] leading-tight text-[var(--ink-secondary)]"
                        >
                          v{{ cit.docVersion }}
                        </span>
                      </span>
                      <ArchivalBadge
                        :tone="
                          cit.verification === 'verified'
                            ? 'success'
                            : cit.verification === 'reference'
                              ? 'info'
                              : 'danger'
                        "
                        mono
                        class="shrink-0"
                      >
                        G3 {{ (cit.supportScore * 100).toFixed(0) }}%
                      </ArchivalBadge>
                    </div>
                    <p class="mt-1.5 line-clamp-2 text-[11px] leading-snug text-[var(--ink-secondary)]">
                      {{ cit.snippet }}
                    </p>
                    <div class="font-mono-data mt-2 flex w-full items-center justify-between text-[10px] text-[var(--ink-tertiary)]">
                      <span>
                        {{
                          uniqueSortedPages(cit.positions).length > 0
                            ? `第 ${uniqueSortedPages(cit.positions).join('/')} 页`
                            : '无 PDF 坐标'
                        }}
                      </span>
                      <span class="inline-flex items-center gap-1 font-medium text-[var(--accent-primary)]">
                        <AppIcon name="target" :size="10" />
                        溯源
                      </span>
                    </div>
                    <img
                      v-if="cit.imageUrl"
                      :src="cit.imageUrl"
                      :alt="`引用 [${cit.index}] 附图`"
                      class="mt-2 max-h-24 w-auto rounded-md border border-[var(--rule-hairline)] object-contain"
                    />
                  </button>
                </div>
              </div>

              <!-- Timings footnote -->
              <div
                v-if="msg.timingsMs"
                class="font-mono-data mt-3.5 flex flex-wrap gap-x-3 gap-y-1 border-t border-[var(--rule-hairline)] pt-2.5 text-[10px] text-[var(--ink-tertiary)]"
              >
                <span>检索 {{ formatLatencyMs(msg.timingsMs.retrieve) }}</span>
                <span>生成 {{ formatLatencyMs(msg.timingsMs.generate) }}</span>
                <span>核验 {{ formatLatencyMs(msg.timingsMs.verify) }}</span>
                <span class="font-semibold text-[var(--ink-secondary)]">
                  合计 {{ formatLatencyMs(msg.timingsMs.total) }}
                </span>
              </div>
            </article>
          </template>
          <div ref="bottomRef" />
        </div>
      </div>

      <!-- Prompt Composer -->
      <div class="border-t border-[var(--rule-hairline)] bg-[var(--surface-panel)]/90 px-4 py-3 backdrop-blur-sm lg:px-6">
        <form
          class="mx-auto max-w-3xl rounded-2xl border border-[var(--rule-strong)]/80 bg-[var(--surface-panel)] p-2.5 shadow-[var(--shadow-card)] transition-all focus-within:border-[var(--accent-primary)] focus-within:ring-2 focus-within:ring-[var(--accent-primary)]/15"
          @submit.prevent="handleSend()"
        >
          <textarea
            v-model="input"
            rows="2"
            placeholder="输入研究或审阅问题（Enter 发送，Shift+Enter 换行）…"
            :disabled="streaming"
            class="max-h-36 min-h-[44px] w-full resize-none bg-transparent px-1.5 py-1 text-[13px] leading-relaxed text-[var(--ink-primary)] placeholder:text-[var(--ink-tertiary)] focus:outline-none disabled:opacity-60"
            @keydown="handleComposerKeyDown"
          />
          <div class="mt-1.5 flex items-center justify-between gap-2 border-t border-[var(--rule-hairline)]/75 pt-2">
            <div class="flex flex-wrap items-center gap-1.5 text-[11px] text-[var(--ink-tertiary)]">
              <span
                :class="[
                  'inline-flex items-center gap-1 rounded-full px-2 py-0.5 text-[10.5px] font-medium',
                  chatMode === 'deep'
                    ? 'bg-[var(--accent-primary-soft)] text-[var(--accent-primary)]'
                    : 'bg-[var(--surface-recessed)] text-[var(--ink-secondary)]',
                ]"
              >
                <template v-if="chatMode === 'deep'">
                  <AppIcon name="sparkles" :size="10" />
                  深度思考
                </template>
                <template v-else-if="fastMode">快速检索</template>
                <template v-else>基础检索</template>
              </span>
              <span
                v-if="enableSemanticVerify"
                class="rounded-full bg-[var(--status-verified-bg)] px-2 py-0.5 text-[10.5px] font-medium text-[var(--status-verified)]"
              >
                G4 核验
              </span>
              <span
                v-if="selectedDocIds.length > 0"
                class="font-mono-data rounded-full bg-[var(--surface-recessed)] px-2 py-0.5 text-[10.5px] text-[var(--ink-secondary)]"
              >
                限定 {{ selectedDocIds.length }} 份
              </span>
            </div>

            <button
              v-if="streaming"
              type="button"
              class="inline-flex items-center gap-1.5 rounded-xl bg-[var(--status-danger)] px-3.5 py-1.5 text-[12px] font-medium text-white shadow-xs transition-opacity hover:opacity-90"
              @click="handleStopStreaming"
            >
              <AppIcon name="stop" :size="12" />
              停止生成
            </button>
            <button
              v-else
              type="submit"
              :disabled="!input.trim()"
              class="inline-flex items-center gap-1.5 rounded-xl bg-[var(--accent-primary)] px-4 py-1.5 text-[12px] font-medium text-white shadow-xs transition-colors hover:bg-[var(--accent-primary-hover)] disabled:opacity-40"
            >
              <AppIcon name="send" :size="13" />
              发送
            </button>
          </div>
        </form>
      </div>
    </section>

    <!-- Right collapsible inspection pane: PDF Trace / 4-5 Stage Retrieval Debug -->
    <aside
      v-if="rightOpen"
      class="fixed inset-y-0 right-0 top-[52px] z-30 flex w-[min(92vw,480px)] shrink-0 flex-col border-l border-[var(--rule-hairline)] bg-[var(--surface-panel)] shadow-2xl lg:static lg:z-auto lg:w-[390px] lg:shadow-none xl:w-[440px] 2xl:w-[500px]"
    >
      <div class="flex items-center justify-between border-b border-[var(--rule-hairline)] bg-[var(--surface-panel)] px-3 py-2">
        <div
          class="flex items-center gap-1 rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-recessed)]/85 p-0.5"
          role="tablist"
        >
          <button
            type="button"
            role="tab"
            :aria-selected="rightTab === 'pdf'"
            :class="[
              'rounded-md px-2.5 py-1 text-[12px] font-medium transition-all',
              rightTab === 'pdf'
                ? 'bg-[var(--surface-panel)] text-[var(--accent-primary)] shadow-2xs'
                : 'text-[var(--ink-secondary)] hover:text-[var(--ink-primary)]',
            ]"
            @click="rightTab = 'pdf'"
          >
            PDF 原文溯源
          </button>
          <button
            type="button"
            role="tab"
            :aria-selected="rightTab === 'debug'"
            :class="[
              'rounded-md px-2.5 py-1 text-[12px] font-medium transition-all',
              rightTab === 'debug'
                ? 'bg-[var(--surface-panel)] text-[var(--accent-primary)] shadow-2xs'
                : 'text-[var(--ink-secondary)] hover:text-[var(--ink-primary)]',
            ]"
            @click="rightTab = 'debug'"
          >
            三路检索调试
          </button>
        </div>

        <button
          type="button"
          aria-label="关闭右侧溯源栏"
          class="rounded-lg p-1 text-[var(--ink-tertiary)] hover:bg-[var(--surface-hover)] hover:text-[var(--ink-primary)] lg:hidden"
          @click="rightOpen = false"
        >
          <AppIcon name="close" :size="14" />
        </button>
      </div>

      <div class="min-h-0 flex-1 overflow-hidden">
        <div v-if="rightTab === 'pdf'" class="flex h-full min-h-0 flex-col">
          <div class="min-h-0 flex-1">
            <PdfCanvasOverlay
              :doc-id="pdfTarget?.docId ?? null"
              :doc-name="pdfTarget?.docName"
              :is-pdf="pdfTarget?.isPdf ?? true"
              :positions="pdfTarget?.positions ?? []"
              :focus-key="pdfTarget?.focusTick ?? 0"
              :excerpt="pdfTarget?.excerpt"
              :heading-path="pdfTarget?.headingPath"
              :image-url="pdfTarget?.imageUrl"
              :highlight-label="pdfTarget?.highlightLabel"
            />
          </div>
          <div
            v-if="pdfTarget?.excerpt"
            class="archival-scroll max-h-36 shrink-0 overflow-y-auto border-t border-[var(--rule-hairline)] bg-[var(--surface-panel)] px-3.5 py-2.5"
          >
            <div class="mb-1 flex items-center justify-between gap-2 text-[11px]">
              <span class="font-semibold text-[var(--ink-primary)]">命中片段摘录</span>
              <span
                v-if="pdfTarget.supportScore !== undefined"
                class="font-mono-data rounded-full bg-[var(--accent-primary-soft)] px-2 py-0.5 text-[10px] font-medium text-[var(--accent-primary)]"
              >
                G3 支撑分 {{ (pdfTarget.supportScore * 100).toFixed(1) }}%
              </span>
            </div>
            <p class="whitespace-pre-wrap text-[11.5px] leading-relaxed text-[var(--ink-secondary)]">
              {{ pdfTarget.excerpt }}
            </p>
          </div>
        </div>

        <RetrievalDebugPanel
          v-else
          :initial-query="lastUserQuery"
          :selected-doc-ids="selectedDocIds"
          :access-role="accessRole"
          :department="departmentFilter"
          :heading-path="effectiveHeadingPath"
          :bypass-cache="bypassCache"
          @inspect-hit="handleInspectDebugHit"
        />
      </div>
    </aside>

    <GlossaryModal :open="glossaryOpen" @close="glossaryOpen = false" />
  </div>
</template>
