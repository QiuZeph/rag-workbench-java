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
  departmentLabel,
  DOCUMENT_STATUS_META,
  formatLatencyMs,
  formatShortTime,
  parseHeadingKeywords,
  QUERY_ROLE_OPTIONS,
  roleLabel,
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

const ECOMMERCE_DEMO_PROMPTS = [
  {
    question: '数码家电（EC-3C）的佣金费率和发货时效是多少？',
    hint: '表格精准查数 · 原文高亮',
  },
  {
    question: '数码家电和服饰鞋包的佣金费率有什么区别？',
    hint: '跨行双类目对比',
  },
  {
    question: '退货退款审核时效是多久？大促期间有冲突吗？',
    hint: '冲突条款双引用',
  },
  {
    question: '七天无理由退货和运费险怎么理赔？',
    hint: '售后规则核验',
  },
] as const;

const INDUSTRIAL_DEMO_PROMPTS = [
  {
    question: 'VX-204B 的额定功率和检查周期是多少？',
    hint: '规格表精准查数',
  },
  {
    question: 'VX-204B 和 VX-204C 的额定功率有什么区别？',
    hint: '双型号参数对比',
  },
  {
    question: '变频器过热或积灰时应如何排查处理？',
    hint: '维护手册操作指引',
  },
  {
    question: 'LOTO 检修前的安全步骤是什么？',
    hint: '安全规范核验',
  },
] as const;

const ECOMMERCE_FOLLOWUP_POOL = [
  '数码家电（EC-3C）的佣金费率和发货时效是多少？',
  '数码家电和服饰鞋包的佣金费率有什么区别？',
  '退货退款审核时效是多久？大促期间有冲突吗？',
  '七天无理由退货和运费险怎么理赔？',
  '生鲜食品的发货时效和延迟发货赔付标准是什么？',
  '商家结算周期和对账时间是什么？',
  '跨境海外仓关税补贴标准是什么？',
] as const;

const INDUSTRIAL_FOLLOWUP_POOL = [
  'VX-204B 的额定功率和检查周期是多少？',
  'VX-204B 和 VX-204C 的额定功率有什么区别？',
  '变频器过热时应如何排查？',
  'LOTO 检修前的安全步骤是什么？',
  'VX-204B 的保修期是多久？',
  '北美仓库的退货政策是什么？',
] as const;

// Calm Onyx-style defaults: left rail open on desktop, right PDF split view closed until citation click
const leftOpen = ref(true);
const rightOpen = ref(false);
const rightTab = ref<'pdf' | 'debug'>('pdf');
const docScopeOpen = ref(false);
const settingsOpen = ref(false);
const settingsPopoverRef = ref<HTMLDivElement | null>(null);

// Per-message collapsible engineering trace state (collapsed by default for zero clutter)
const expandedTraceIds = ref<Record<string, boolean>>({});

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

const activeSettingsCount = computed(() => {
  let n = 0;
  if (accessRole.value !== 'admin') n += 1;
  if (departmentFilter.value !== 'all') n += 1;
  if (effectiveHeadingPath.value.length > 0) n += 1;
  if (chatMode.value !== 'deep' && fastMode.value) n += 1;
  if (enableSemanticVerify.value) n += 1;
  if (bypassCache.value) n += 1;
  return n;
});

const lastAssistantId = computed(() => {
  for (let i = messages.value.length - 1; i >= 0; i -= 1) {
    if (messages.value[i].role === 'assistant') return messages.value[i].id;
  }
  return null;
});

const isIndustrialCorpus = computed(
  () =>
    docs.value.length > 0 &&
    docs.value.some((d) => d.id === 'demo-specification' || d.name.includes('VX-204')) &&
    !docs.value.some((d) => d.id.startsWith('demo-ecom-') || d.name.includes('电商')),
);

const demoPrompts = computed(() =>
  isIndustrialCorpus.value ? INDUSTRIAL_DEMO_PROMPTS : ECOMMERCE_DEMO_PROMPTS,
);

const followupSuggestions = computed(() => {
  const asked = new Set(
    messages.value.filter((m) => m.role === 'user').map((m) => m.text.trim()),
  );
  const pool = isIndustrialCorpus.value ? INDUSTRIAL_FOLLOWUP_POOL : ECOMMERCE_FOLLOWUP_POOL;
  return pool.filter((q) => !asked.has(q)).slice(0, 3);
});

function toggleTrace(msgId: string) {
  expandedTraceIds.value = {
    ...expandedTraceIds.value,
    [msgId]: !expandedTraceIds.value[msgId],
  };
}

function isTraceExpanded(msgId: string): boolean {
  return Boolean(expandedTraceIds.value[msgId]);
}

function hasEngineeringTrace(msg: ChatMessageItem): boolean {
  return Boolean(
    (msg.stages && msg.stages.length > 0) ||
      msg.meta ||
      msg.retrieval ||
      msg.verification ||
      msg.timingsMs,
  );
}

function traceStatusTone(msg: ChatMessageItem): 'success' | 'warn' | 'danger' | 'accent' {
  if (msg.verification?.degradeLevel === 'refused') return 'danger';
  if (
    msg.verification?.degradeLevel &&
    msg.verification.degradeLevel !== 'normal'
  ) {
    return 'warn';
  }
  if (msg.stages && msg.stages.length > 0) return 'accent';
  return 'success';
}

function traceSummaryLabel(msg: ChatMessageItem): string {
  const parts: string[] = [];
  if (msg.stages && msg.stages.length > 0) {
    parts.push(`深度查证 ${msg.stages.length} 步`);
  } else if (msg.verification?.degradeLevel === 'refused') {
    parts.push('证据不足已拒答');
  } else if (msg.verification?.degradeLevel && msg.verification.degradeLevel !== 'normal') {
    parts.push('证据受限提示');
  } else {
    parts.push('已完成溯源核验');
  }
  if (msg.citations && msg.citations.length > 0) {
    parts.push(`${msg.citations.length} 条引用`);
  }
  if (msg.meta?.cacheHit || msg.retrieval?.cacheHit) {
    parts.push('缓存命中');
  }
  if (msg.timingsMs) {
    parts.push(formatLatencyMs(msg.timingsMs.total));
  }
  return parts.join(' · ');
}

const STAGE_PROGRESS: Record<string, string> = {
  plan: '分析问题',
  prefetch: '查找相关文档',
  research: '核对文档内容',
  draft: '整理要点',
  sca: '检查依据是否充分',
  rewrite: '补充查找资料',
  answer: '核实引用并生成回答',
  degraded: '切换到基础检索',
};

function streamingStageLabel(msg: ChatMessageItem): string {
  const last = msg.stages?.[msg.stages.length - 1];
  if (!last) return '正在检索文档并生成回答…';
  return `深度查证中 · ${STAGE_PROGRESS[last.stage] ?? '正在核对资料'}…`;
}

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

function resetAdvancedSettings() {
  accessRole.value = 'admin';
  departmentFilter.value = 'all';
  clearHeadingFilters();
  fastMode.value = false;
  enableSemanticVerify.value = false;
  bypassCache.value = false;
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

function openDebugDrawer() {
  rightOpen.value = true;
  rightTab.value = 'debug';
  settingsOpen.value = false;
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

function handleSettingsPointerDown(event: MouseEvent) {
  if (
    settingsOpen.value &&
    settingsPopoverRef.value &&
    !settingsPopoverRef.value.contains(event.target as Node)
  ) {
    settingsOpen.value = false;
  }
}

function handleGlobalKeyDown(event: KeyboardEvent) {
  if (event.key === 'Escape') {
    settingsOpen.value = false;
  }
}

watch(settingsOpen, (open) => {
  if (open) {
    document.addEventListener('mousedown', handleSettingsPointerDown);
    document.addEventListener('keydown', handleGlobalKeyDown);
  } else {
    document.removeEventListener('mousedown', handleSettingsPointerDown);
    document.removeEventListener('keydown', handleGlobalKeyDown);
  }
});

onMounted(() => {
  if (typeof window !== 'undefined' && window.innerWidth < 1024) {
    leftOpen.value = false;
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
          excerpt: '点击对话中的引用编号（如 [1]）即可在右侧定位并高亮原页区域。',
          headingPath: [],
          focusTick: 1,
        };
      }

      if (sessionRes.items.length > 0) {
        await loadSessionTurns(sessionRes.items[0].sessionId);
      } else {
        const created = await createSession({ title: '新对话' });
        if (signal.aborted) return;
        activeSessionId.value = created.sessionId;
        sessions.value = [
          {
            sessionId: created.sessionId,
            title: '新对话',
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
  document.removeEventListener('mousedown', handleSettingsPointerDown);
  document.removeEventListener('keydown', handleGlobalKeyDown);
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
      title: `新对话 ${formatShortTime(Date.now())}`,
      docIds: selectedDocIds.value.length > 0 ? selectedDocIds.value : undefined,
    });
    activeSessionId.value = created.sessionId;
    messages.value = [];
    rightOpen.value = false;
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
        const created = await createSession({ title: '新对话' });
        activeSessionId.value = created.sessionId;
        messages.value = [];
        sessions.value = [
          {
            sessionId: created.sessionId,
            title: '新对话',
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

function toggleDeepMode() {
  if (chatMode.value === 'deep') {
    chatMode.value = 'basic';
  } else {
    chatMode.value = 'deep';
    fastMode.value = false;
  }
}

async function handleSend(explicitQuestion?: string) {
  const question = (explicitQuestion ?? input.value).trim();
  if (!question || streaming.value) return;

  pageError.value = null;
  settingsOpen.value = false;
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
          return { ...msg, error: event.message, streaming: false };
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

  const sendWithSession = (sid: string) =>
    streamChat(
      {
        sessionId: sid,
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

  try {
    try {
      await sendWithSession(targetSessionId);
    } catch (err) {
      if (!controller.signal.aborted && err instanceof ApiClientError && err.status === 404) {
        const recreated = await createSession({
          title: question.slice(0, 24),
          docIds: selectedDocIds.value.length > 0 ? selectedDocIds.value : undefined,
        });
        targetSessionId = recreated.sessionId;
        activeSessionId.value = recreated.sessionId;
        messages.value = messages.value.map((m) =>
          m.id === assistantMsgId ? { ...m, text: '', error: undefined, streaming: true } : m,
        );
        await sendWithSession(targetSessionId);
      } else {
        throw err;
      }
    }
  } catch (err) {
    if (!controller.signal.aborted) {
      const message = err instanceof Error ? err.message : '问答中断，请重试';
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
      class="fixed inset-0 top-[52px] z-20 bg-slate-950/20 backdrop-blur-[1px] lg:hidden"
      aria-hidden="true"
      @click="
        leftOpen = false;
        rightOpen = false;
      "
    />

    <!-- Left Rail (Onyx-inspired: clean New Chat + Session History + collapsible Doc Scope + Tools) -->
    <aside
      v-if="leftOpen"
      class="fixed inset-y-0 left-0 top-[52px] z-30 flex w-[260px] shrink-0 flex-col border-r border-[var(--rule-hairline)] bg-[var(--surface-panel)] shadow-xl lg:static lg:z-auto lg:w-[252px] lg:shadow-none"
    >
      <!-- Top New Chat CTA -->
      <div class="flex items-center gap-2 p-3">
        <button
          type="button"
          :disabled="streaming"
          class="flex flex-1 items-center justify-center gap-1.5 rounded-xl bg-[var(--accent-primary)] px-3 py-2 text-[12.5px] font-medium text-white shadow-[var(--shadow-card)] transition-colors hover:bg-[var(--accent-primary-hover)] disabled:opacity-45"
          @click="handleNewSession"
        >
          <AppIcon name="plus" :size="14" />
          新建对话
        </button>
        <button
          type="button"
          aria-label="收起左侧栏"
          class="rounded-lg p-1.5 text-[var(--ink-tertiary)] hover:bg-[var(--surface-hover)] hover:text-[var(--ink-primary)] lg:hidden"
          @click="leftOpen = false"
        >
          <AppIcon name="close" :size="15" />
        </button>
      </div>

      <!-- Optional search when many sessions -->
      <div v-if="sessions.length > 4" class="px-3 pb-2">
        <div class="relative">
          <AppIcon
            name="search"
            :size="12"
            class="pointer-events-none absolute left-2.5 top-1/2 -translate-y-1/2 text-[var(--ink-tertiary)]"
          />
          <input
            v-model="sessionSearch"
            type="search"
            placeholder="搜索历史对话…"
            aria-label="搜索历史会话"
            class="w-full rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] py-1.5 pl-7 pr-2.5 text-[11.5px] text-[var(--ink-primary)] placeholder:text-[var(--ink-tertiary)] focus:border-[var(--accent-primary)] focus:bg-[var(--surface-panel)] focus:outline-none"
          />
        </div>
      </div>

      <!-- Sessions List -->
      <div class="archival-scroll min-h-0 flex-1 overflow-y-auto px-2.5 pb-3">
        <div class="mb-1.5 flex items-center justify-between px-2 pt-1 text-[11px] font-medium text-[var(--ink-tertiary)]">
          <span>历史会话</span>
          <span class="font-mono-data">{{ sessions.length }}</span>
        </div>
        <p
          v-if="filteredSessions.length === 0"
          class="px-2 py-8 text-center text-[11.5px] text-[var(--ink-tertiary)]"
        >
          {{ sessionSearch.trim() ? '无匹配会话' : '暂无历史会话' }}
        </p>
        <ul v-else class="space-y-0.5">
          <li
            v-for="s in filteredSessions"
            :key="s.sessionId"
            :class="[
              'group flex items-center justify-between rounded-xl px-2.5 py-2 text-[12.5px] transition-colors',
              s.sessionId === activeSessionId
                ? 'bg-[var(--accent-primary-soft)] font-medium text-[var(--accent-primary)]'
                : 'text-[var(--ink-secondary)] hover:bg-[var(--surface-hover)] hover:text-[var(--ink-primary)]',
            ]"
          >
            <button
              type="button"
              class="flex min-w-0 flex-1 items-center gap-2 text-left"
              @click="loadSessionTurns(s.sessionId)"
            >
              <AppIcon
                name="chat"
                :size="13"
                :class="[
                  'shrink-0',
                  s.sessionId === activeSessionId
                    ? 'text-[var(--accent-primary)]'
                    : 'text-[var(--ink-tertiary)]',
                ]"
              />
              <span class="min-w-0 flex-1">
                <span class="block truncate">{{ s.title }}</span>
                <span
                  :class="[
                    'font-mono-data block text-[10px]',
                    s.sessionId === activeSessionId
                      ? 'text-[var(--accent-primary)]/70'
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

      <!-- Collapsible Document Scope Drawer (stays tidy by default) -->
      <div class="border-t border-[var(--rule-hairline)] bg-[var(--surface-subtle)]/70">
        <button
          type="button"
          :aria-expanded="docScopeOpen"
          class="flex w-full items-center justify-between px-3.5 py-2.5 text-[12px] text-[var(--ink-secondary)] transition-colors hover:bg-[var(--surface-hover)] hover:text-[var(--ink-primary)]"
          @click="docScopeOpen = !docScopeOpen"
        >
          <span class="inline-flex items-center gap-2 font-medium">
            <AppIcon name="database" :size="13" class="text-[var(--ink-tertiary)]" />
            <span>检索文档范围</span>
          </span>
          <span class="inline-flex items-center gap-1.5 text-[11px]">
            <span
              :class="[
                'font-mono-data rounded-full px-1.5 py-0.5 text-[10px]',
                selectedDocIds.length > 0
                  ? 'bg-[var(--accent-primary-soft)] font-medium text-[var(--accent-primary)]'
                  : 'bg-[var(--surface-recessed)] text-[var(--ink-tertiary)]',
              ]"
            >
              {{ selectedDocIds.length > 0 ? `已选 ${selectedDocIds.length}` : `全部 ${indexedDocs.length}` }}
            </span>
            <AppIcon
              name="chevron-down"
              :size="12"
              :class="['transition-transform', docScopeOpen ? 'rotate-180' : '']"
            />
          </span>
        </button>

        <div
          v-if="docScopeOpen"
          class="archival-scroll max-h-52 space-y-1.5 overflow-y-auto border-t border-[var(--rule-hairline)] bg-[var(--surface-panel)] p-2.5"
        >
          <div class="flex items-center justify-between px-1 text-[10.5px] text-[var(--ink-tertiary)]">
            <span>勾选后仅在所选文档内检索</span>
            <button
              v-if="selectedDocIds.length > 0"
              type="button"
              class="font-medium text-[var(--accent-primary)] hover:underline"
              @click="selectedDocIds = []"
            >
              重置
            </button>
          </div>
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
              'flex cursor-pointer items-start gap-2 rounded-lg border px-2 py-1.5 text-[11px] transition-colors',
              selectedDocIds.includes(d.id)
                ? 'border-[var(--accent-primary-border)] bg-[var(--accent-primary-soft)]/70'
                : 'border-[var(--rule-hairline)] bg-[var(--surface-subtle)] hover:border-[var(--rule-strong)]',
            ]"
          >
            <input
              type="checkbox"
              :checked="selectedDocIds.includes(d.id)"
              class="mt-0.5 accent-[var(--accent-primary)]"
              @change="toggleDocScope(d.id)"
            />
            <span class="min-w-0 flex-1">
              <span :title="d.name" class="block truncate font-medium text-[var(--ink-primary)]">{{ d.name }}</span>
              <span class="mt-0.5 block text-[11px] text-[var(--ink-tertiary)]">
                {{ d.ext.toUpperCase() }} · {{ departmentLabel(d.department) }}
              </span>
            </span>
          </label>

          <div
            v-if="archivedDocs.length > 0"
            class="mt-2 space-y-1 border-t border-[var(--rule-hairline)] pt-2"
          >
            <span class="block px-1 text-[10px] text-[var(--ink-tertiary)]">
              已归档版本（{{ archivedDocs.length }}）
            </span>
            <label
              v-for="d in archivedDocs"
              :key="d.id"
              :class="[
                'flex cursor-pointer items-start gap-2 rounded-lg border px-2 py-1.5 text-[11px] opacity-80 transition-colors hover:opacity-100',
                selectedDocIds.includes(d.id)
                  ? 'border-[var(--accent-primary-border)] bg-[var(--accent-primary-soft)]/70'
                  : 'border-[var(--rule-hairline)] bg-[var(--surface-subtle)]',
              ]"
            >
              <input
                type="checkbox"
                :checked="selectedDocIds.includes(d.id)"
                class="mt-0.5 accent-[var(--accent-primary)]"
                @change="toggleDocScope(d.id)"
              />
              <span class="min-w-0 flex-1">
                <span class="block truncate font-medium text-[var(--ink-secondary)]">
                  {{ d.name }}（{{ DOCUMENT_STATUS_META.archived.label }}）
                </span>
              </span>
            </label>
          </div>
        </div>
      </div>

      <!-- Quiet bottom utilities: Glossary & Retrieval Debug -->
      <div class="grid grid-cols-2 gap-1.5 border-t border-[var(--rule-hairline)] bg-[var(--surface-subtle)] p-2.5 text-[11.5px]">
        <button
          type="button"
          class="inline-flex items-center justify-center gap-1.5 rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-panel)] py-1.5 font-medium text-[var(--ink-secondary)] transition-colors hover:border-[var(--accent-primary-border)] hover:text-[var(--accent-primary)]"
          @click="glossaryOpen = true"
        >
          <AppIcon name="book" :size="13" />
          领域术语库
        </button>
        <button
          type="button"
          class="inline-flex items-center justify-center gap-1.5 rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-panel)] py-1.5 font-medium text-[var(--ink-secondary)] transition-colors hover:border-[var(--accent-primary-border)] hover:text-[var(--accent-primary)]"
          @click="openDebugDrawer"
        >
          <AppIcon name="search" :size="13" />
          检索调试
        </button>
      </div>
    </aside>

    <!-- Center Column: Spacious Onyx-Style Multi-turn Conversation -->
    <section class="flex min-h-0 min-w-0 flex-1 flex-col bg-[var(--surface-canvas)]">
      <!-- Slim quiet sub-header -->
      <div class="flex items-center justify-between gap-2 border-b border-[var(--rule-hairline)] bg-[var(--surface-panel)]/90 px-3.5 py-2 backdrop-blur-xs">
        <div class="flex min-w-0 items-center gap-2">
          <button
            type="button"
            aria-label="切换左侧会话栏"
            :class="[
              'rounded-lg border p-1.5 transition-colors',
              leftOpen
                ? 'border-[var(--rule-hairline)] bg-[var(--surface-subtle)] text-[var(--ink-secondary)] hover:text-[var(--ink-primary)]'
                : 'border-[var(--accent-primary-border)] bg-[var(--accent-primary-soft)] text-[var(--accent-primary)]',
            ]"
            @click="leftOpen = !leftOpen"
          >
            <AppIcon name="panel-left" :size="14" />
          </button>

          <h1 class="font-editorial truncate text-[14px] font-semibold text-[var(--ink-primary)]">
            {{ activeSession?.title || '企业知识问答' }}
          </h1>

          <!-- Show active non-default filter chips inline only when customized -->
          <div class="hidden flex-wrap items-center gap-1.5 md:flex">
            <button
              v-if="selectedDocIds.length > 0"
              type="button"
              class="inline-flex items-center gap-1 rounded-full bg-[var(--accent-primary-soft)] px-2 py-0.5 text-[10.5px] font-medium text-[var(--accent-primary)]"
              @click="selectedDocIds = []"
            >
              限定 {{ selectedDocIds.length }} 份文档
              <AppIcon name="close" :size="10" />
            </button>
            <button
              v-if="accessRole !== 'admin'"
              type="button"
              class="font-mono-data inline-flex items-center gap-1 rounded-full bg-[var(--accent-primary-soft)] px-2 py-0.5 text-[10.5px] font-medium text-[var(--accent-primary)]"
              @click="accessRole = 'admin'"
            >
              角色 {{ roleLabel(accessRole) }}
              <AppIcon name="close" :size="10" />
            </button>
            <button
              v-if="departmentFilter !== 'all'"
              type="button"
              class="font-mono-data inline-flex items-center gap-1 rounded-full bg-[var(--status-reference-bg)] px-2 py-0.5 text-[10.5px] font-medium text-[var(--status-reference)]"
              @click="departmentFilter = 'all'"
            >
              部门 {{ departmentLabel(departmentFilter) }}
              <AppIcon name="close" :size="10" />
            </button>
            <button
              v-if="effectiveHeadingPath.length > 0"
              type="button"
              class="font-mono-data inline-flex items-center gap-1 rounded-full bg-[var(--surface-recessed)] px-2 py-0.5 text-[10.5px] text-[var(--ink-secondary)]"
              @click="clearHeadingFilters"
            >
              章节 {{ effectiveHeadingPath.join('/') }}
              <AppIcon name="close" :size="10" />
            </button>
          </div>
        </div>

        <button
          type="button"
          aria-label="切换右侧溯源与调试栏"
          :class="[
            'inline-flex shrink-0 items-center gap-1.5 rounded-lg border px-2.5 py-1.5 text-[12px] font-medium transition-colors',
            rightOpen
              ? 'border-[var(--accent-primary-border)] bg-[var(--accent-primary-soft)] text-[var(--accent-primary)]'
              : 'border-[var(--rule-hairline)] bg-[var(--surface-panel)] text-[var(--ink-secondary)] hover:border-[var(--rule-strong)] hover:text-[var(--ink-primary)]',
          ]"
          @click="rightOpen = !rightOpen"
        >
          <AppIcon name="panel-right" :size="14" />
          <span class="hidden sm:inline">{{ rightOpen ? '收起对照' : '原文与调试' }}</span>
        </button>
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
      <div class="archival-scroll min-h-0 flex-1 overflow-y-auto px-4 py-6 lg:px-8">
        <!-- Empty state (Onyx + Azure RAG clean guided starter prompts) -->
        <div
          v-if="messages.length === 0"
          class="mx-auto flex min-h-full max-w-2xl flex-col justify-center py-6"
        >
          <div class="text-center">
            <span class="mx-auto inline-flex h-12 w-12 items-center justify-center rounded-2xl bg-[var(--accent-primary-soft)] text-[var(--accent-primary)]">
              <AppIcon name="archive" :size="22" />
            </span>
            <h2 class="font-editorial mt-4 text-2xl font-semibold tracking-tight text-[var(--ink-primary)]">
              有什么想从文档里查的？
            </h2>
            <p class="mx-auto mt-2 max-w-lg text-[13.5px] leading-relaxed text-[var(--ink-secondary)]">
              点击回答中的 <code class="font-mono-data rounded bg-[var(--surface-recessed)] px-1 py-0.5 text-[12px] text-[var(--accent-primary)]">[1]</code> 即可在右侧查看引用原文。
            </p>
          </div>

          <div class="mt-8 grid grid-cols-1 gap-3 sm:grid-cols-2">
            <button
              v-for="item in demoPrompts"
              :key="item.question"
              type="button"
              class="group flex flex-col justify-between rounded-2xl border border-[var(--rule-hairline)] bg-[var(--surface-panel)] p-4 text-left shadow-[var(--shadow-card)] transition-all hover:-translate-y-0.5 hover:border-[var(--accent-primary-border)]"
              @click="handleSend(item.question)"
            >
              <span class="text-[13.5px] font-medium leading-snug text-[var(--ink-primary)] group-hover:text-[var(--accent-primary)]">
                {{ item.question }}
              </span>
              <span class="mt-3 flex items-center justify-between text-[11px] text-[var(--ink-tertiary)]">
                <span>{{ item.hint }}</span>
                <AppIcon
                  name="arrow-right"
                  :size="13"
                  class="transition-transform group-hover:translate-x-0.5 group-hover:text-[var(--accent-primary)]"
                />
              </span>
            </button>
          </div>
        </div>

        <!-- Conversation Thread -->
        <div v-else class="mx-auto max-w-3xl space-y-6">
          <template v-for="msg in messages" :key="msg.id">
            <!-- User Bubble -->
            <div v-if="msg.role === 'user'" class="flex justify-end">
              <div class="max-w-[82%] wrap-anywhere whitespace-pre-wrap rounded-2xl rounded-tr-sm bg-[var(--bubble-user)] px-4 py-2.5 text-[14px] leading-relaxed text-[var(--bubble-ink)]">
                {{ msg.text }}
              </div>
            </div>

            <div
              v-else-if="msg.error && !msg.text && !hasEngineeringTrace(msg) && !msg.citations?.length"
              role="alert"
              class="flex items-center gap-2 rounded-xl border border-[var(--status-danger-border)] bg-[var(--status-danger-bg)] px-4 py-3 text-[13px] text-[var(--status-danger)]"
            >
              <AppIcon name="alert" :size="15" />
              {{ msg.error }}
            </div>

            <!-- Assistant Turn -->
            <article
              v-else
              class="rounded-2xl border border-[var(--rule-hairline)] bg-[var(--surface-panel)] p-5 shadow-[var(--shadow-card)]"
            >
              <!-- Single-Line Collapsible Trace Pill (Clean by default, full engineering details on click) -->
              <div v-if="msg.streaming || hasEngineeringTrace(msg)" class="mb-3.5">
                <div
                  v-if="msg.streaming"
                  class="inline-flex items-center gap-2 rounded-full border border-[var(--accent-primary-border)] bg-[var(--accent-primary-soft)]/70 px-3 py-1 text-[11.5px] font-medium text-[var(--accent-primary)]"
                >
                  <span class="h-2 w-2 animate-pulse rounded-full bg-[var(--accent-primary)]" />
                  <span>{{ streamingStageLabel(msg) }}</span>
                </div>

                <button
                  v-else-if="hasEngineeringTrace(msg)"
                  type="button"
                  :aria-expanded="isTraceExpanded(msg.id)"
                  class="inline-flex items-center gap-2 rounded-full border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-3 py-1 text-[11.5px] text-[var(--ink-secondary)] transition-colors hover:border-[var(--rule-strong)] hover:bg-[var(--surface-hover)] hover:text-[var(--ink-primary)]"
                  @click="toggleTrace(msg.id)"
                >
                  <span
                    :class="[
                      'h-2 w-2 rounded-full',
                      traceStatusTone(msg) === 'success'
                        ? 'bg-[var(--status-verified)]'
                        : traceStatusTone(msg) === 'accent'
                          ? 'bg-[var(--accent-primary)]'
                          : traceStatusTone(msg) === 'warn'
                            ? 'bg-[var(--status-warn)]'
                            : 'bg-[var(--status-danger)]',
                    ]"
                  />
                  <span class="font-medium">{{ traceSummaryLabel(msg) }}</span>
                  <span class="text-[11px] text-[var(--ink-tertiary)]">
                    {{ isTraceExpanded(msg.id) ? '收起详情' : '查证详情' }}
                  </span>
                  <AppIcon
                    name="chevron-down"
                    :size="12"
                    :class="['transition-transform', isTraceExpanded(msg.id) ? 'rotate-180' : '']"
                  />
                </button>

                <!-- Expanded Engineering Details Drawer (100% of original diagnostics preserved!) -->
                <div
                  v-if="!msg.streaming && isTraceExpanded(msg.id)"
                  class="mt-2.5 space-y-3 rounded-xl border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] p-3.5 text-[11.5px]"
                >
                  <!-- Agentic stage timeline -->
                  <div v-if="msg.stages && msg.stages.length > 0">
                    <div class="mb-1.5 flex items-center justify-between gap-2">
                      <span class="inline-flex items-center gap-1.5 font-semibold text-[var(--accent-primary)]">
                        <AppIcon name="sparkles" :size="12" />
                        Agentic 深度查证轨迹
                      </span>
                      <span class="font-mono-data text-[10.5px] text-[var(--ink-tertiary)]">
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
                      class="mt-1.5 text-[11px] text-[var(--ink-secondary)]"
                    >
                      {{ msg.stages[msg.stages.length - 1].message }}
                    </p>
                  </div>

                  <!-- Route & Retrieval Meta -->
                  <div v-if="msg.meta" class="space-y-1.5">
                    <div class="flex flex-wrap items-center gap-1.5">
                      <span class="font-semibold text-[var(--ink-secondary)]">检索路由</span>
                      <ArchivalBadge tone="info" mono>{{ msg.meta.route.intent }}</ArchivalBadge>
                      <ArchivalBadge tone="neutral" mono>{{ msg.meta.route.complexity }}</ArchivalBadge>
                      <ArchivalBadge v-if="msg.meta.cacheHit || msg.retrieval?.cacheHit" tone="success" mono>
                        <AppIcon name="zap" :size="11" />
                        缓存命中
                      </ArchivalBadge>
                      <ArchivalBadge v-if="msg.meta.hydeDoc" tone="accent" mono>
                        HyDE{{ msg.retrieval?.hydeCount !== undefined ? ` ${msg.retrieval.hydeCount}` : '' }}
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
                        角色 {{ roleLabel(msg.meta.appliedFilters.accessRole) }}
                      </ArchivalBadge>
                      <ArchivalBadge v-if="msg.meta.appliedFilters?.department" tone="info" mono>
                        部门 {{ departmentLabel(msg.meta.appliedFilters.department) }}
                      </ArchivalBadge>
                      <ArchivalBadge v-if="msg.meta.appliedFilters?.headingPath?.length" tone="neutral" mono>
                        章节 {{ msg.meta.appliedFilters.headingPath.join(' / ') }}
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

                  <!-- G1-G4 Verification Gates -->
                  <div v-if="msg.verification" class="flex flex-wrap items-center gap-1.5">
                    <span class="font-semibold text-[var(--ink-secondary)]">核验闸门</span>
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

                  <!-- Timings -->
                  <div
                    v-if="msg.timingsMs"
                    class="font-mono-data flex flex-wrap gap-x-3 gap-y-1 border-t border-[var(--rule-hairline)] pt-2 text-[10.5px] text-[var(--ink-tertiary)]"
                  >
                    <span>检索 {{ formatLatencyMs(msg.timingsMs.retrieve) }}</span>
                    <span>生成 {{ formatLatencyMs(msg.timingsMs.generate) }}</span>
                    <span>核验 {{ formatLatencyMs(msg.timingsMs.verify) }}</span>
                    <span class="font-semibold text-[var(--ink-secondary)]">
                      合计 {{ formatLatencyMs(msg.timingsMs.total) }}
                    </span>
                  </div>
                </div>
              </div>

              <!-- Important Refusal / Degradation Notice (always visible when triggered) -->
              <div
                v-if="msg.verification?.notice"
                class="mb-3 flex items-start gap-2 rounded-xl border border-[var(--status-warn-border)] bg-[var(--status-warn-bg)] px-3.5 py-2.5 text-[12.5px] text-[var(--status-warn)]"
              >
                <AppIcon name="alert" :size="15" class="mt-0.5 shrink-0" />
                <span>{{ msg.verification.notice }}</span>
              </div>

              <!-- Primary Answer Prose with clickable [n] citations -->
              <div class="text-[14.5px] leading-[1.75] text-[var(--ink-primary)]">
                <CitationText
                  v-if="msg.text"
                  :text="msg.text"
                  :citations="msg.citations"
                  :term-hits="msg.meta?.termHits"
                  :active-citation-index="rightOpen ? (pdfTarget?.citationIndex ?? null) : null"
                  @select-citation="handleSelectCitation"
                />
                <div
                  v-else-if="msg.streaming"
                  class="py-1 text-[13px] text-[var(--ink-tertiary)]"
                >
                  正在组织答案…
                </div>
              </div>

              <div
                v-if="msg.error"
                class="mt-3 rounded-xl border border-[var(--status-danger-border)] bg-[var(--status-danger-bg)] px-3.5 py-2.5 text-[12.5px] text-[var(--status-danger)]"
              >
                {{ msg.error }}
              </div>

              <!-- Clean Citation Sources (clicking opens right-hand kotaemon PDF split view) -->
              <div
                v-if="msg.citations && msg.citations.length > 0"
                class="mt-4 border-t border-[var(--rule-hairline)] pt-3.5"
              >
                <p class="mb-2 flex items-center gap-1.5 text-[11.5px] font-medium text-[var(--ink-tertiary)]">
                  <AppIcon name="document" :size="12" class="text-[var(--accent-primary)]" />
                  参考来源（点击在右侧对照原文高亮）
                </p>
                <div class="grid grid-cols-1 gap-2 sm:grid-cols-2">
                  <button
                    v-for="cit in msg.citations"
                    :key="`${msg.id}-cit-${cit.index}`"
                    type="button"
                    :class="[
                      'group flex flex-col rounded-xl border p-3 text-left transition-all',
                      rightOpen && pdfTarget?.docId === cit.docId && pdfTarget?.citationIndex === cit.index
                        ? 'border-[var(--accent-primary)] bg-[var(--accent-primary-soft)]/55 ring-1 ring-[var(--accent-primary)]/20'
                        : 'border-[var(--rule-hairline)] bg-[var(--surface-subtle)] hover:border-[var(--accent-primary-border)] hover:bg-[var(--surface-panel)]',
                    ]"
                    @click="handleSelectCitation(cit)"
                  >
                    <div class="flex w-full items-center justify-between gap-2">
                      <span class="flex min-w-0 items-center gap-1.5">
                        <span
                          :class="[
                            'font-mono-data shrink-0 rounded-md px-1.5 py-0.5 text-[10px] font-semibold',
                            rightOpen && pdfTarget?.docId === cit.docId && pdfTarget?.citationIndex === cit.index
                              ? 'bg-[var(--accent-primary)] text-white'
                              : 'bg-[var(--ink-primary)] text-white',
                          ]"
                        >
                          [{{ cit.index }}]
                        </span>
                        <span class="truncate text-[12px] font-semibold text-[var(--ink-primary)]">
                          {{ cit.docName }}
                        </span>
                      </span>
                      <span class="font-mono-data shrink-0 text-[10.5px] text-[var(--ink-tertiary)]">
                        {{
                          uniqueSortedPages(cit.positions).length > 0
                            ? `第 ${uniqueSortedPages(cit.positions).join('、')} 页`
                            : '文本片段'
                        }}
                      </span>
                    </div>
                    <p class="mt-1.5 line-clamp-2 text-[11.5px] leading-snug text-[var(--ink-secondary)]">
                      {{ cit.snippet }}
                    </p>
                    <div class="mt-2 flex w-full items-center justify-between text-[10.5px]">
                      <span class="font-mono-data text-[var(--ink-tertiary)]">
                        匹配度 {{ (cit.supportScore * 100).toFixed(0) }}%
                      </span>
                      <span class="inline-flex items-center gap-1 font-medium text-[var(--accent-primary)]">
                        对照原文
                        <AppIcon name="arrow-right" :size="10" />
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

              <!-- Contextual Follow-up Prompts on latest finished message -->
              <div
                v-if="!msg.streaming && !msg.error && msg.id === lastAssistantId && followupSuggestions.length > 0"
                class="mt-4 border-t border-[var(--rule-hairline)]/70 pt-3"
              >
                <p class="mb-2 text-[11px] font-medium text-[var(--ink-tertiary)]">继续追问</p>
                <div class="flex flex-wrap gap-1.5">
                  <button
                    v-for="q in followupSuggestions"
                    :key="q"
                    type="button"
                    class="rounded-full border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-3 py-1 text-[12px] text-[var(--ink-secondary)] transition-colors hover:border-[var(--accent-primary-border)] hover:bg-[var(--accent-primary-soft)]/50 hover:text-[var(--accent-primary)]"
                    @click="handleSend(q)"
                  >
                    {{ q }}
                  </button>
                </div>
              </div>
            </article>
          </template>
          <div ref="bottomRef" />
        </div>
      </div>

      <!-- Bottom Clean Floating Composer (Onyx-style + upward Advanced Settings popover) -->
      <div class="px-4 pb-4 pt-2 lg:px-8">
        <div ref="settingsPopoverRef" class="relative mx-auto max-w-3xl">
          <!-- Advanced Retrieval / ACL / Verification Settings Popover (keeps 100% controls cleanly tucked away) -->
          <div
            v-if="settingsOpen"
            role="dialog"
            aria-label="高级检索与权限设置"
            class="absolute bottom-full left-0 z-40 mb-2.5 w-full max-w-lg rounded-2xl border border-[var(--rule-hairline)] bg-[var(--surface-panel)] p-4 shadow-[var(--shadow-popover)]"
          >
            <div class="mb-3 flex items-center justify-between border-b border-[var(--rule-hairline)] pb-2.5">
              <div>
                <h3 class="text-[13px] font-semibold text-[var(--ink-primary)]">高级检索与权限设置</h3>
                <p class="text-[11px] text-[var(--ink-tertiary)]">
                  按角色、部门、章节过滤知识库，或开启语义核验与跳过缓存
                </p>
              </div>
              <div class="flex items-center gap-2">
                <button
                  v-if="activeSettingsCount > 0"
                  type="button"
                  class="text-[11px] font-medium text-[var(--accent-primary)] hover:underline"
                  @click="resetAdvancedSettings"
                >
                  恢复默认
                </button>
                <button
                  type="button"
                  aria-label="关闭高级设置"
                  class="rounded-md p-1 text-[var(--ink-tertiary)] hover:bg-[var(--surface-hover)] hover:text-[var(--ink-primary)]"
                  @click="settingsOpen = false"
                >
                  <AppIcon name="close" :size="13" />
                </button>
              </div>
            </div>

            <div class="space-y-3 text-[12px]">
              <!-- Access Role -->
              <div>
                <span class="mb-1.5 block text-[11.5px] font-medium text-[var(--ink-secondary)]">
                  模拟访问角色
                </span>
                <div class="flex flex-wrap gap-1 rounded-xl border border-[var(--rule-hairline)] bg-[var(--surface-recessed)]/70 p-1">
                  <button
                    v-for="opt in QUERY_ROLE_OPTIONS"
                    :key="opt.value"
                    type="button"
                    :aria-pressed="accessRole === opt.value"
                    :title="opt.label"
                    :class="[
                      'rounded-lg px-2.5 py-1 text-[12px] transition-all',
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

              <!-- Department + Heading Path -->
              <div class="grid grid-cols-1 gap-2.5 sm:grid-cols-2">
                <div>
                  <label for="chat-department-filter" class="mb-1 block text-[11.5px] font-medium text-[var(--ink-secondary)]">
                    所属部门
                  </label>
                  <select
                    id="chat-department-filter"
                    v-model="departmentFilter"
                    class="font-mono-data w-full rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-panel)] px-2.5 py-1.5 text-[11.5px] text-[var(--ink-primary)] focus:border-[var(--accent-primary)] focus:outline-none"
                  >
                    <option value="all">全部</option>
                    <option v-for="dept in DEPARTMENT_OPTIONS" :key="dept.value" :value="dept.value">
                      {{ dept.label }}
                    </option>
                  </select>
                </div>

                <div>
                  <label for="chat-heading-filter" class="mb-1 block text-[11.5px] font-medium text-[var(--ink-secondary)]">
                    限定章节（回车添加）
                  </label>
                  <div class="flex flex-wrap items-center gap-1 rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-panel)] px-2 py-1 focus-within:border-[var(--accent-primary)]">
                    <span
                      v-for="kw in headingKeywords"
                      :key="kw"
                      class="font-mono-data inline-flex items-center gap-1 rounded-full bg-[var(--accent-primary-soft)] px-2 py-0.5 text-[10px] font-medium text-[var(--accent-primary)]"
                    >
                      §{{ kw }}
                      <button
                        type="button"
                        :aria-label="`移除章节过滤 ${kw}`"
                        @click="removeHeadingKeyword(kw)"
                      >
                        <AppIcon name="close" :size="9" />
                      </button>
                    </span>
                    <input
                      id="chat-heading-filter"
                      :value="headingInput"
                      type="text"
                      placeholder="输入章节关键词…"
                      class="min-w-[90px] flex-1 bg-transparent text-[11.5px] text-[var(--ink-primary)] placeholder:text-[var(--ink-tertiary)] focus:outline-none"
                      @input="handleHeadingInputChange"
                      @keydown="handleHeadingKeyDown"
                      @blur="headingInput.trim() && commitHeadingInput()"
                    />
                  </div>
                </div>
              </div>

              <!-- Boolean toggles -->
              <div class="grid grid-cols-1 gap-2 border-t border-[var(--rule-hairline)] pt-2.5 sm:grid-cols-3">
                <label
                  :class="[
                    'flex items-center justify-between rounded-lg border border-[var(--rule-hairline)] px-2.5 py-1.5 text-[11.5px]',
                    chatMode === 'deep' ? 'cursor-not-allowed opacity-50' : 'cursor-pointer hover:bg-[var(--surface-hover)]',
                  ]"
                  :title="chatMode === 'deep' ? '深度思考模式下不启用快速模式' : undefined"
                >
                  <span>快速模式</span>
                  <input
                    type="checkbox"
                    :checked="chatMode === 'deep' ? false : fastMode"
                    :disabled="chatMode === 'deep'"
                    class="h-3.5 w-3.5 accent-[var(--accent-primary)]"
                    @change="fastMode = ($event.target as HTMLInputElement).checked"
                  />
                </label>

                <label class="flex cursor-pointer items-center justify-between rounded-lg border border-[var(--rule-hairline)] px-2.5 py-1.5 text-[11.5px] hover:bg-[var(--surface-hover)]">
                  <span>语义核验</span>
                  <input
                    v-model="enableSemanticVerify"
                    type="checkbox"
                    class="h-3.5 w-3.5 accent-[var(--accent-primary)]"
                  />
                </label>

                <label class="flex cursor-pointer items-center justify-between rounded-lg border border-[var(--rule-hairline)] px-2.5 py-1.5 text-[11.5px] hover:bg-[var(--surface-hover)]">
                  <span>跳过缓存</span>
                  <input
                    v-model="bypassCache"
                    type="checkbox"
                    class="h-3.5 w-3.5 accent-[var(--accent-primary)]"
                  />
                </label>
              </div>
            </div>
          </div>

          <!-- Composer Form -->
          <form
            class="rounded-2xl border border-[var(--rule-strong)]/80 bg-[var(--surface-panel)] p-3 shadow-[0_4px_16px_-4px_rgba(15,23,42,0.08)] transition-all focus-within:border-[var(--accent-primary)] focus-within:ring-2 focus-within:ring-[var(--accent-primary)]/14"
            @submit.prevent="handleSend()"
          >
            <textarea
              v-model="input"
              rows="2"
              placeholder="输入问题，按回车发送…"
              :disabled="streaming"
              class="max-h-36 min-h-[44px] w-full resize-none bg-transparent px-1 py-0.5 text-[13.5px] leading-relaxed text-[var(--ink-primary)] placeholder:text-[var(--ink-tertiary)] focus:outline-none disabled:opacity-60"
              @keydown="handleComposerKeyDown"
            />
            <div class="mt-2 flex items-center justify-between gap-2 border-t border-[var(--rule-hairline)]/70 pt-2">
              <div class="flex flex-wrap items-center gap-1.5">
                <!-- Deep Thinking Toggle Pill -->
                <button
                  type="button"
                  :disabled="streaming"
                  :aria-pressed="chatMode === 'deep'"
                  :class="[
                    'inline-flex items-center gap-1.5 rounded-full border px-3 py-1 text-[11.5px] font-medium transition-all disabled:opacity-45',
                    chatMode === 'deep'
                      ? 'border-[var(--accent-primary)] bg-[var(--accent-primary-soft)] text-[var(--accent-primary)]'
                      : 'border-[var(--rule-hairline)] bg-[var(--surface-subtle)] text-[var(--ink-secondary)] hover:border-[var(--rule-strong)] hover:text-[var(--ink-primary)]',
                  ]"
                  @click="toggleDeepMode"
                >
                  <AppIcon name="sparkles" :size="12" />
                  深度思考
                </button>

                <!-- Advanced Settings Popover Trigger -->
                <button
                  type="button"
                  :aria-expanded="settingsOpen"
                  aria-haspopup="dialog"
                  :class="[
                    'inline-flex items-center gap-1.5 rounded-full border px-3 py-1 text-[11.5px] font-medium transition-all',
                    settingsOpen || activeSettingsCount > 0
                      ? 'border-[var(--accent-primary-border)] bg-[var(--accent-primary-soft)]/70 text-[var(--accent-primary)]'
                      : 'border-[var(--rule-hairline)] bg-[var(--surface-subtle)] text-[var(--ink-secondary)] hover:border-[var(--rule-strong)] hover:text-[var(--ink-primary)]',
                  ]"
                  @click="settingsOpen = !settingsOpen"
                >
                  <AppIcon name="shield" :size="12" />
                  <span>高级设置</span>
                  <span
                    v-if="activeSettingsCount > 0"
                    class="font-mono-data rounded-full bg-[var(--accent-primary)] px-1.5 py-0 text-[10px] text-white"
                  >
                    {{ activeSettingsCount }}
                  </span>
                </button>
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
                class="inline-flex items-center gap-1.5 rounded-xl bg-[var(--accent-primary)] px-4 py-1.5 text-[12.5px] font-medium text-white shadow-xs transition-colors hover:bg-[var(--accent-primary-hover)] disabled:opacity-40"
              >
                <AppIcon name="send" :size="13" />
                发送
              </button>
            </div>
          </form>
        </div>
      </div>
    </section>

    <!-- Right On-Demand Split Panel (kotaemon-inspired: opens when clicking [1] citation or Debug, closable at ALL widths) -->
    <aside
      v-if="rightOpen"
      class="fixed inset-y-0 right-0 top-[52px] z-30 flex w-[min(92vw,500px)] shrink-0 flex-col border-l border-[var(--rule-hairline)] bg-[var(--surface-panel)] shadow-2xl lg:static lg:z-auto lg:w-[420px] lg:shadow-none xl:w-[460px] 2xl:w-[520px]"
    >
      <div class="flex items-center justify-between border-b border-[var(--rule-hairline)] bg-[var(--surface-panel)] px-3 py-2">
        <div
          class="flex items-center gap-1 rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-recessed)]/80 p-0.5"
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
            PDF 原文对照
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
          title="关闭对照栏"
          class="rounded-lg p-1.5 text-[var(--ink-tertiary)] transition-colors hover:bg-[var(--surface-hover)] hover:text-[var(--ink-primary)]"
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
                原文匹配度 {{ (pdfTarget.supportScore * 100).toFixed(1) }}%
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
