// @vitest-environment happy-dom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import { createMemoryHistory } from 'vue-router';
import type {
  ChunkItem,
  DocumentItem,
  DocumentQualityReport,
  EvalReportDetail,
  GlossaryTerm,
  RetrieveDebugResult,
} from '@/shared/contracts';
import {
  ApiClientError,
  createSession,
  getClientId,
  listDocuments,
  listSessions,
  parseSseFrame,
  rechunkDocument,
  updateDocumentAccess,
} from '@/lib/api-client';
import { createBackendProxy, DEFAULT_BACKEND_TARGET } from '@vue-app/proxy-config.mjs';
import { createWorkbenchRouter } from '@vue-app/router';
import App from '@vue-app/App.vue';
import CitationText from '@vue-app/components/CitationText.vue';
import RetrievalDebugPanel from '@vue-app/components/RetrievalDebugPanel.vue';
import GlossaryModal from '@vue-app/components/GlossaryModal.vue';
import HomePage from '@vue-app/pages/HomePage.vue';
import ChatPage from '@vue-app/pages/ChatPage.vue';
import DocsPage from '@vue-app/pages/DocsPage.vue';
import ReviewPage from '@vue-app/pages/ReviewPage.vue';
import EvalPage from '@vue-app/pages/EvalPage.vue';

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  });
}

function sseResponse(frames: string[]): Response {
  const encoder = new TextEncoder();
  const stream = new ReadableStream<Uint8Array>({
    start(controller) {
      for (const frame of frames) {
        controller.enqueue(encoder.encode(`${frame}\n\n`));
      }
      controller.close();
    },
  });
  return new Response(stream, {
    status: 200,
    headers: { 'Content-Type': 'text/event-stream; charset=utf-8' },
  });
}

const SAMPLE_HEALTH = {
  status: 'ready',
  mode: 'mock',
  docStoreMode: 'hybrid-dual',
  services: {
    mysql: true,
    redis: true,
    elasticsearch: true,
    milvus: true,
    minio: true,
  },
  models: {
    fast: 'qwen-turbo',
    balanced: 'qwen-plus',
    premium: 'qwen-max',
    embed: 'text-embedding-v4',
    rerank: 'gte-rerank-v2',
    vlmOcr: 'qwen-vl-ocr',
  },
  indexedChunks: 12,
};

const SAMPLE_DOC: DocumentItem = {
  id: 'doc-spec-1',
  name: 'VX-204 Drive Specifications.pdf',
  ext: 'pdf',
  bytes: 24576,
  sha256: 'abcdef1234567890abcdef1234567890',
  version: 2,
  status: 'reviewing',
  pipelineType: 'table_kv',
  parser: 'pdfjs-native',
  chunker: 'table_kv',
  pageCount: 2,
  chunkCount: 2,
  needsReviewCount: 1,
  errorMsg: null,
  department: 'ops',
  accessRoles: ['ops', 'admin'],
  createdAt: 1796342400000,
  updatedAt: 1796342500000,
  reviewMode: 'on_risk',
  qualityStatus: 'review_required',
  qualityIssueCount: 1,
  layoutSnapshotKey: 'doc-spec-1/layout.json',
  qualityReportKey: 'doc-spec-1/quality.json',
  docSummary: 'VX-204 变频驱动额定功率与周期检查规范。',
  docKeywords: ['VX-204', '变频器'],
  enrichmentStatus: 'completed',
};

const SAMPLE_INDEXED_DOC: DocumentItem = {
  ...SAMPLE_DOC,
  id: 'doc-manual-1',
  name: '变频器维护手册.md',
  ext: 'md',
  status: 'indexed',
  pipelineType: 'general_section',
  needsReviewCount: 0,
  qualityStatus: 'passed',
  qualityIssueCount: 0,
  department: 'general',
  accessRoles: ['all'],
};

const SAMPLE_CHUNKS: ChunkItem[] = [
  {
    id: 'chunk-1',
    docId: 'doc-spec-1',
    docName: SAMPLE_DOC.name,
    ordinal: 1,
    kind: 'table',
    content: '| Model | Rated power |\n| VX-204B | 7.5 kW |',
    contentForEmbed: 'VX-204B 7.5 kW',
    parentId: null,
    positions: [
      { page: 1, rect: [48.5, 299.25, 100.0, 220.0], pageSize: [595.28, 841.89] },
      { page: 2, rect: [52.25, 316.25, 34.75, 88.0], pageSize: [841.89, 595.28] },
    ],
    headingPath: ['VX-204', 'Maintenance intervals'],
    imageUrl: null,
    tokens: 32,
    version: 2,
    needsReview: true,
    meta: {
      parser: 'pdfjs-native',
      pipelineType: 'table_kv',
      tableHeaderDeduped: true,
      qualityIssueCodes: ['LOW_OCR_CONF'],
      qualitySeverity: 'review',
    },
  },
  {
    id: 'chunk-2',
    docId: 'doc-spec-1',
    docName: SAMPLE_DOC.name,
    ordinal: 2,
    kind: 'text',
    content: '检修前必须断开主电源并加锁挂牌（LOTO），确认母线电压低于 25V。',
    contentForEmbed: 'LOTO 断电检修 25V',
    parentId: null,
    positions: [],
    headingPath: ['VX-204', 'Safety'],
    imageUrl: null,
    tokens: 28,
    version: 2,
    needsReview: false,
    meta: {
      parser: 'pdfjs-native',
      pipelineType: 'table_kv',
    },
  },
];

const SAMPLE_QUALITY: DocumentQualityReport = {
  docId: 'doc-spec-1',
  docVersion: 2,
  parser: 'pdfjs-native',
  ext: 'pdf',
  overallStatus: 'review_required',
  errorCount: 0,
  reviewCount: 1,
  warningCount: 0,
  openReviewCount: 1,
  checkedAt: 1796342500000,
  summary: '检测到 1 项待人工复核异常',
  issues: [
    {
      id: 'issue-1',
      code: 'LOW_OCR_CONF',
      severity: 'review',
      docId: 'doc-spec-1',
      docVersion: 2,
      chunkId: 'chunk-1',
      page: 1,
      reason: '表格识别置信度偏低',
      actualValue: '0.72',
      threshold: '0.85',
      suggestion: '请核对表格数值后确认或修订',
      status: 'open',
    },
  ],
};

const SAMPLE_EVAL_DETAIL: EvalReportDetail = {
  id: 'eval-partial-1',
  datasetId: 'dataset-u1',
  datasetVersion: 'u1-v2',
  createdAt: 1796342400000,
  corpusVersion: 'abc1234567890',
  gitSha: '3c5ab6612345',
  groups: ['B0', 'B1'],
  partial: true,
  abortCode: 'PROVIDER_TIMEOUT',
  abortedGroup: 'B1',
  abortedQuestionId: 'q-002',
  models: {
    embedding: 'text-embedding-v4',
    embeddingDimensions: 1024,
    rerank: 'gte-rerank-v2',
    llm: 'qwen-plus',
  },
  metrics: [
    {
      group: 'B0',
      label: 'BM25 基线',
      n: 2,
      recallAt5: 0.5,
      recallAt10: 0.6,
      precisionAt5: 0.4,
      mrr: 0.55,
      ndcgAt10: 0.58,
      hitRateAt10: 0.6,
      p50LatencyMs: 18,
      avgCitations: 1.5,
      noCitationRate: 0,
      deltaRecallAt10VsB0: 0,
      refusalAccuracy: 1,
      judgeFaithfulness: 0.85,
      judgeRelevancy: 0.8,
      judgeCompleteness: 0.78,
    },
    {
      group: 'B1',
      label: 'BM25 + 向量混合',
      n: 2,
      recallAt5: 0.75,
      recallAt10: 0.85,
      precisionAt5: 0.6,
      mrr: 0.8,
      ndcgAt10: 0.82,
      hitRateAt10: 0.85,
      p50LatencyMs: 32,
      avgCitations: 2.0,
      noCitationRate: 0,
      deltaRecallAt10VsB0: 0.25,
      refusalAccuracy: 1,
      judgeFaithfulness: 0.92,
      judgeRelevancy: 0.9,
      judgeCompleteness: 0.88,
    },
  ],
  subsets: [
    { group: 'B0', subset: 'FACT_LOOKUP', n: 1, recallAt10: 0.6, deltaRecallAt10VsB0: 0 },
    { group: 'B1', subset: 'FACT_LOOKUP', n: 1, recallAt10: 0.9, deltaRecallAt10VsB0: 0.3 },
  ],
  judgeSamples: [
    { questionId: 'q-001', group: 'B1', faithfulness: 0.95, relevancy: 0.92, completeness: 0.9 },
  ],
  questions: [
    {
      questionId: 'q-001',
      query: 'VX-204B 额定功率是多少？',
      group: 'B1',
      retrievedIds: ['chunk-1'],
      goldChunkIds: ['chunk-1'],
      recallAt10: 1.0,
      deltaRecallAt10VsB0: 0.4,
      latencyMs: 31,
    },
    {
      questionId: 'q-002',
      query: '火星基地退货政策是什么？',
      group: 'B1',
      retrievedIds: [],
      goldChunkIds: [],
      recallAt10: 0,
      deltaRecallAt10VsB0: 0,
      latencyMs: 25,
      refused: true,
    },
  ],
};

describe('Vite proxy configuration for Java backend', () => {
  it('proxies /api, /actuator, and /mcp to 127.0.0.1:8080 with SSE-safe settings', () => {
    const proxy = createBackendProxy();
    expect(Object.keys(proxy).sort()).toEqual(['/actuator', '/api', '/mcp']);
    expect(proxy['/api'].target).toBe(DEFAULT_BACKEND_TARGET);
    expect(proxy['/actuator'].target).toBe(DEFAULT_BACKEND_TARGET);
    expect(proxy['/mcp'].target).toBe(DEFAULT_BACKEND_TARGET);
    expect(proxy['/api'].timeout).toBe(0);
    expect(proxy['/api'].proxyTimeout).toBe(0);
    expect(proxy['/mcp'].timeout).toBe(0);

    const custom = createBackendProxy('http://127.0.0.1:18080');
    expect(custom['/api'].target).toBe('http://127.0.0.1:18080');
  });
});

describe('API client & Java contract alignment', () => {
  const fetchMock = vi.fn<typeof fetch>();

  beforeEach(() => {
    vi.stubGlobal('fetch', fetchMock);
    fetchMock.mockReset();
  });

  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('sends Java-supported query/body fields for docs, sessions, and rechunk', async () => {
    fetchMock.mockResolvedValueOnce(jsonResponse({ items: [] }));
    await listDocuments({
      status: 'reviewing',
      pipelineType: 'table_kv',
      reviewMode: 'on_risk',
      qualityStatus: 'review_required',
      q: 'VX',
    });
    expect(fetchMock.mock.calls[0][0]).toBe(
      '/api/docs?status=reviewing&pipelineType=table_kv&reviewMode=on_risk&qualityStatus=review_required&q=VX',
    );

    fetchMock.mockResolvedValueOnce(jsonResponse({ document: SAMPLE_DOC, syncedChunks: 2 }));
    await updateDocumentAccess('doc-spec-1', {
      department: 'ops',
      accessRoles: ['ops', 'admin'],
      reviewMode: 'manual',
    });
    expect(fetchMock.mock.calls[1][0]).toBe('/api/docs/doc-spec-1');
    expect(JSON.parse(String(fetchMock.mock.calls[1][1]?.body))).toEqual({
      department: 'ops',
      accessRoles: ['ops', 'admin'],
      reviewMode: 'manual',
    });

    fetchMock.mockResolvedValueOnce(jsonResponse({ items: [] }));
    await listSessions({ accessRole: 'ops', department: 'ops' });
    expect(fetchMock.mock.calls[2][0]).toBe('/api/sessions?accessRole=ops&department=ops');
    const clientId = getClientId();
    expect(clientId).toBeTruthy();
    expect((fetchMock.mock.calls[2][1]?.headers as Record<string, string>)['X-Client-Id']).toBe(clientId);

    fetchMock.mockResolvedValueOnce(jsonResponse({ sessionId: 's-1', createdAt: 1000 }, 201));
    await createSession({ title: '测试会话', accessRole: 'finance', department: 'all' });
    expect(JSON.parse(String(fetchMock.mock.calls[3][1]?.body))).toEqual({
      title: '测试会话',
      accessRole: 'finance',
    });
    expect((fetchMock.mock.calls[3][1]?.headers as Record<string, string>)['X-Client-Id']).toBe(clientId);

    fetchMock.mockResolvedValueOnce(
      jsonResponse({
        error: {
          code: 'MANUAL_EDITS_PROTECTED',
          message: '文档已发布或存在人工修订',
          retryable: false,
          details: {},
        },
      }, 409),
    );
    await expect(rechunkDocument('doc-spec-1', { forceOverwrite: false })).rejects.toMatchObject({
      status: 409,
      code: 'MANUAL_EDITS_PROTECTED',
    } satisfies Partial<ApiClientError>);
  });

  it('normalizes both Java delta tokens and legacy text tokens in SSE frames', () => {
    const javaToken = parseSseFrame('event: token\ndata: {"type":"token","delta":"7.5 kW"}');
    expect(javaToken).toEqual({ type: 'token', delta: '7.5 kW' });

    const legacyToken = parseSseFrame('event: token\ndata: {"type":"token","text":"hello"}');
    expect(legacyToken?.type).toBe('token');
    if (legacyToken?.type === 'token') {
      expect(legacyToken.delta).toBe('hello');
    }

    const stage = parseSseFrame(
      'event: stage\ndata: {"type":"stage","stage":"sca","round":1,"totalSlots":2,"coveredSlots":2,"evidenceCount":3,"terminationReason":"SUFFICIENT"}',
    );
    expect(stage?.type).toBe('stage');
    if (stage?.type === 'stage') {
      expect(stage.coveredSlots).toBe(2);
      expect(stage.terminationReason).toBe('SUFFICIENT');
    }
  });
});

describe('Vue 3 RAG Workbench pages and components', () => {
  const fetchMock = vi.fn<typeof fetch>();

  beforeEach(() => {
    vi.stubGlobal('fetch', fetchMock);
    fetchMock.mockReset();
    Element.prototype.scrollIntoView = vi.fn();
  });

  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('renders HomePage with dynamic review link and live health without fabricated numbers', async () => {
    fetchMock.mockImplementation(async (input) => {
      const url = String(input);
      if (url === '/api/health') return jsonResponse(SAMPLE_HEALTH);
      if (url.startsWith('/api/docs')) return jsonResponse({ items: [SAMPLE_DOC] });
      return jsonResponse({}, 404);
    });

    const router = createWorkbenchRouter(createMemoryHistory());
    await router.push('/');
    await router.isReady();

    const wrapper = mount(HomePage, { global: { plugins: [router] } });
    await flushPromises();

    expect(wrapper.text()).toContain('可追溯档案审阅与科研情报工作台');
    expect(wrapper.text()).toContain('后端 ready · mock · 已索引 12 块');
    expect(wrapper.html()).toContain('/docs/doc-spec-1/review');
  });

  it('supports ChatPage deep-mode SSE streaming, citations, ACL pre-filters, and debug panel', async () => {
    const debugResult: RetrieveDebugResult = {
      originalQuery: 'VX-204B',
      rewrittenQuery: 'VX-204B 变频器 额定功率',
      expansionTerms: ['变频器'],
      termHits: [{ surface: 'VFD', term: '变频器', definition: '调频驱动设备', score: 0.95 }],
      route: {
        intent: 'FACT_LOOKUP',
        needsHyde: false,
        complexity: 'balanced',
        reason: '参数查询',
      },
      relaxPass: false,
      cacheHit: true,
      appliedFilters: { accessRole: 'ops', department: 'ops', headingPath: ['参数'] },
      bm25Top: [],
      vectorTop: [],
      rrfTop: [],
      finalTop: [
        {
          chunkId: 'chunk-1',
          docId: 'doc-spec-1',
          docName: SAMPLE_DOC.name,
          docVersion: 2,
          kind: 'table',
          snippet: 'VX-204B 额定功率 7.5 kW',
          positions: SAMPLE_CHUNKS[0].positions,
          headingPath: ['VX-204'],
          scores: { bm25: 1.2, vector: 0.88, rrf: 0.91, final: 0.95 },
        },
      ],
      timingsMs: { route: 1, glossary: 1, hyde: 0, bm25: 3, vector: 5, rrf: 1, rerank: 4, total: 15 },
    };

    const glossaryTerms: GlossaryTerm[] = [
      {
        id: 't1',
        term: '变频器',
        synonyms: ['VFD'],
        definition: '调节交流电机转速的设备',
        contextTags: ['电机'],
        domain: '设备维护',
      },
    ];

    let capturedChatBody: Record<string, unknown> | null = null;

    fetchMock.mockImplementation(async (input, init) => {
      const url = String(input);
      const method = init?.method ?? 'GET';
      if (url === '/api/health') return jsonResponse(SAMPLE_HEALTH);
      if (url === '/api/sessions' && method === 'GET') {
        return jsonResponse({
          items: [{ sessionId: 'sess-1', title: '测试会话', updatedAt: 1796342500000, turnCount: 0 }],
        });
      }
      if (url === '/api/sessions/sess-1') {
        return jsonResponse({
          sessionId: 'sess-1',
          state: {
            sessionId: 'sess-1',
            turns: [],
            resolvedQuery: '',
            entities: {},
            filters: {},
            lastCitations: [],
          },
          turns: [],
        });
      }
      if (url.startsWith('/api/docs') && !url.includes('/file')) {
        return jsonResponse({ items: [SAMPLE_INDEXED_DOC, SAMPLE_DOC] });
      }
      if (url === '/api/chat' && method === 'POST') {
        capturedChatBody = JSON.parse(String(init?.body)) as Record<string, unknown>;
        return sseResponse([
          'event: stage\ndata: {"type":"stage","stage":"plan","round":1,"totalSlots":2,"coveredSlots":1,"evidenceCount":2,"message":"拆分 2 个槽位"}',
          'event: stage\ndata: {"type":"stage","stage":"answer","round":1,"totalSlots":2,"coveredSlots":2,"evidenceCount":2,"terminationReason":"SUFFICIENT"}',
          'event: meta\ndata: {"type":"meta","route":{"intent":"FACT_LOOKUP","needsHyde":false,"complexity":"balanced","reason":"参数查证"},"resolvedQuery":"VX-204B 额定功率","termHits":[{"surface":"VFD","term":"变频器","definition":"调频驱动","score":0.9}],"appliedFilters":{"accessRole":"ops","department":"ops","headingPath":["参数"]}}',
          'event: retrieval\ndata: {"type":"retrieval","evidenceLevel":"normal","relaxPass":false,"bm25Count":2,"vectorCount":2,"topHits":[]}',
          'event: token\ndata: {"type":"token","delta":"VX-204B 的额定功率为 7.5 kW [1]。"}',
          `event: citations\ndata: ${JSON.stringify({
            type: 'citations',
            items: [
              {
                index: 1,
                chunkId: 'chunk-1',
                docId: 'doc-spec-1',
                docName: SAMPLE_DOC.name,
                docVersion: 2,
                kind: 'table',
                snippet: 'VX-204B | 7.5 kW',
                headingPath: ['VX-204'],
                positions: SAMPLE_CHUNKS[0].positions,
                verification: 'verified',
                supportScore: 0.92,
              },
            ],
          })}`,
          'event: verification\ndata: {"type":"verification","degradeLevel":"normal","gates":{"g1Retrieval":"pass","g2Citation":"pass","g3StringMatch":"pass","g4Semantic":"skipped"},"notice":null}',
          'event: done\ndata: {"type":"done","turnId":"turn-1","timingsMs":{"retrieve":12,"generate":40,"verify":3,"total":55}}',
        ]);
      }
      if (url === '/api/retrieve/debug') return jsonResponse(debugResult);
      if (url.startsWith('/api/glossary')) return jsonResponse({ items: glossaryTerms });
      return new Response('', { status: 404 });
    });

    const wrapper = mount(ChatPage);
    await flushPromises();

    // Right PDF/debug drawer starts closed for an uncluttered Onyx-style default view
    expect(wrapper.find('button[role="tab"]').exists()).toBe(false);

    const scope = wrapper.findAll('button').find((b) => b.text().includes('检索文档范围'));
    await scope!.trigger('click');
    expect(wrapper.text()).toContain('MD · 通用');
    expect(wrapper.text()).not.toMatch(/v2 ·|general|\bops\b/);
    await wrapper.get('input[type="checkbox"]').setValue(true);

    // Open Advanced Settings popover, switch role to ops, department to ops, heading keyword
    const settingsBtn = wrapper.findAll('button').find((b) => b.text().includes('高级设置'));
    expect(settingsBtn).toBeTruthy();
    await settingsBtn!.trigger('click');

    expect(wrapper.findAll('#chat-department-filter option').map((o) => o.text()))
      .toEqual(['全部', '通用', '财务', '运维', '法务']);
    const roleButtons = wrapper.findAll('[role="dialog"] button[aria-pressed]');
    expect(roleButtons.map((b) => b.text())).toEqual(['管理员', '运维', '财务', '访客']);
    const opsBtn = roleButtons.find((b) => b.text() === '运维');
    expect(opsBtn).toBeTruthy();
    await opsBtn!.trigger('click');

    await wrapper.find('#chat-department-filter').setValue('ops');
    const headingInput = wrapper.find('#chat-heading-filter');
    await headingInput.setValue('参数');
    await headingInput.trigger('keydown', { key: 'Enter' });

    const deepBtn = wrapper.findAll('button').find((b) => b.text().includes('深度思考'));
    await deepBtn!.trigger('click');

    await wrapper.find('textarea').setValue('VX-204B 额定功率是多少？');
    await wrapper.find('form').trigger('submit');
    await flushPromises();

    expect(capturedChatBody).toEqual({
      question: 'VX-204B 额定功率是多少？',
      docIds: ['doc-manual-1'],
      enableSemanticVerify: false,
      bypassCache: false,
      sessionId: 'sess-1',
      mode: 'deep',
      fastMode: false,
      accessRole: 'ops',
      department: 'ops',
      headingPath: ['参数'],
    });
    expect(wrapper.text()).toContain('VX-204B 的额定功率为 7.5 kW');
    expect(wrapper.text()).toContain('深度查证 2 步');
    expect(wrapper.text()).toContain('匹配度 92%');
    expect(wrapper.text()).toContain('第 1、2 页');

    // Expand collapsible verification trace pill to inspect full engineering details
    const traceBtn = wrapper.findAll('button').find((b) => b.text().includes('查证详情'));
    expect(traceBtn).toBeTruthy();
    await traceBtn!.trigger('click');
    await flushPromises();
    expect(wrapper.text()).toContain('Agentic 深度查证轨迹');
    expect(wrapper.text()).toContain('G1检索');

    // Click citation card to open kotaemon-style right PDF split view, then switch to retrieval debug
    const citationCard = wrapper.findAll('button').find((b) => b.text().includes('对照原文'));
    expect(citationCard).toBeTruthy();
    await citationCard!.trigger('click');
    await flushPromises();

    const debugTab = wrapper.findAll('button[role="tab"]').find((b) => b.text().includes('三路检索调试'));
    expect(debugTab).toBeTruthy();
    await debugTab!.trigger('click');
    await flushPromises();

    const debugPanel = wrapper.findComponent(RetrievalDebugPanel);
    expect(debugPanel.exists()).toBe(true);
    await debugPanel.find('form').trigger('submit');
    await flushPromises();
    expect(debugPanel.text()).toContain('缓存命中');
    expect(debugPanel.text()).toContain('VX-204B 额定功率 7.5 kW');

    // Open glossary modal
    const glossaryBtn = wrapper.findAll('button').find((b) => b.text().includes('领域术语库'));
    await glossaryBtn!.trigger('click');
    await flushPromises();
    expect(wrapper.findComponent(GlossaryModal).text()).toContain('调节交流电机转速的设备');
  });

  it('shows a Chinese connection error when chat fetch fails', async () => {
    fetchMock.mockImplementation(async (input, init) => {
      if (String(input) === '/api/chat') throw new TypeError('Failed to fetch');
      if (init?.method === 'POST') return jsonResponse({ sessionId: 's1', createdAt: 1 });
      return jsonResponse({ items: [] });
    });
    const wrapper = mount(ChatPage);
    await flushPromises();
    await wrapper.get('textarea').setValue('测试问题');
    await wrapper.get('form').trigger('submit');
    await flushPromises();
    expect(wrapper.text()).toContain('连接后端服务失败，请稍后重试');
    expect(wrapper.text()).not.toMatch(/Failed to fetch|NETWORK_ERROR|继续追问/);
    wrapper.unmount();
  });

  it('keeps upload and parse values unchanged behind Chinese labels', async () => {
    let jobRequests = 0;
    fetchMock.mockImplementation(async (input, init) => {
      if (init?.method === 'POST' && String(input) === '/api/docs') {
        return jsonResponse({ document: SAMPLE_DOC, deduplicated: true });
      }
      if (String(input).endsWith('/parse')) return jsonResponse({ jobId: 'job-1', status: 'parsing' });
      if (String(input).endsWith('/job')) {
        jobRequests += 1;
        return jsonResponse({
          job: { jobId: 'job-1', type: 'parse', state: jobRequests === 1 ? 'running' : 'done', stage: 'chunking', progress: 50 },
        });
      }
      return jsonResponse({ items: [SAMPLE_DOC] });
    });
    const router = createWorkbenchRouter(createMemoryHistory());
    await router.push('/docs');
    const wrapper = mount(DocsPage, { global: { plugins: [router] } });
    await flushPromises();

    expect(wrapper.findAll('#upload-department-select option').map((o) => o.text()))
      .toEqual(['通用', '财务', '运维', '法务']);
    expect(wrapper.findAll('aside button[aria-pressed]').map((b) => b.text()))
      .toEqual(['全员', '财务', '运维', '管理员']);
    expect(wrapper.findAll('aside input[type="radio"]').map((o) => o.attributes('value')))
      .toEqual(['general_section', 'policy_clause', 'table_kv', 'scan_ocr']);
    await wrapper.get('input[value="table_kv"]').setValue(true);
    await wrapper.get('#upload-department-select').setValue('ops');
    await wrapper.get('select[aria-label="选择文档审核模式"]').setValue('auto');
    await wrapper.findAll('aside button').find((b) => b.text() === '运维')!.trigger('click');
    const file = new File(['test'], '数据.csv');
    const input = wrapper.get('#doc-file-input');
    Object.defineProperty(input.element, 'files', { value: [file] });
    await input.trigger('change');
    await flushPromises();
    const upload = fetchMock.mock.calls.find(([url, init]) => url === '/api/docs' && init?.method === 'POST');
    const form = upload![1]!.body as FormData;
    expect(Object.fromEntries(form.entries())).toEqual({
      file, pipelineType: 'table_kv', department: 'ops', accessRoles: '["ops"]', reviewMode: 'auto',
    });
    expect(wrapper.text()).toContain('角色 运维、管理员');
    await wrapper.findAll('button').find((b) => b.text() === '重新解析')!.trigger('click');
    const dialog = wrapper.get('[role="dialog"]');
    expect(dialog.text()).not.toMatch(/table_kv|vlm_ocr|pdfjs|mineru|parserMode/);
    await dialog.findAll('select')[1].setValue('pdfjs');
    await dialog.findAll('button').find((b) => b.text() === '开始解析')!.trigger('click');
    await flushPromises();
    expect(jobRequests).toBe(1);
    expect(wrapper.text()).toContain('划分文档段落');
    const parse = fetchMock.mock.calls.find(([url]) => url === '/api/docs/doc-spec-1/parse');
    expect(JSON.parse(String(parse![1]?.body))).toEqual({
      pipelineType: 'table_kv', parserMode: 'pdfjs', enableOcrFix: false,
    });
    wrapper.unmount();
  });

  it('handles DocsPage ACL/reviewMode updates and rechunk 409 forceOverwrite flow', async () => {
    let rechunkAttempts = 0;
    let patchedPayload: Record<string, unknown> | null = null;

    fetchMock.mockImplementation(async (input, init) => {
      const url = String(input);
      const method = init?.method ?? 'GET';
      if (url === '/api/docs' && method === 'GET') {
        return jsonResponse({ items: [SAMPLE_DOC, SAMPLE_INDEXED_DOC] });
      }
      if (url === '/api/docs/doc-spec-1' && method === 'PATCH') {
        patchedPayload = JSON.parse(String(init?.body)) as Record<string, unknown>;
        return jsonResponse({
          document: { ...SAMPLE_DOC, reviewMode: 'manual', department: 'finance' },
          syncedChunks: 2,
        });
      }
      if (url === '/api/docs/doc-spec-1/rechunk' && method === 'POST') {
        rechunkAttempts += 1;
        const body = JSON.parse(String(init?.body)) as { forceOverwrite?: boolean };
        if (!body.forceOverwrite) {
          return jsonResponse(
            {
              error: {
                code: 'MANUAL_EDITS_PROTECTED',
                message: '文档存在人工修订，拒绝静默覆盖。',
                retryable: false,
                details: {},
              },
            },
            409,
          );
        }
        return jsonResponse({
          document: { ...SAMPLE_DOC, status: 'parsed' },
          quality: SAMPLE_QUALITY,
          chunks: SAMPLE_CHUNKS,
          jobId: null,
        });
      }
      return jsonResponse({}, 404);
    });

    const router = createWorkbenchRouter(createMemoryHistory());
    await router.push('/docs');
    await router.isReady();

    const wrapper = mount(DocsPage, { global: { plugins: [router] } });
    await flushPromises();

    expect(wrapper.text()).toContain('VX-204 Drive Specifications.pdf');
    expect(wrapper.text()).toContain('文档摘要：');
    expect(wrapper.text()).toContain('摘要已生成');

    expect(wrapper.text()).toContain('访问权限');
    expect(wrapper.text()).toContain('审核中');
    expect(wrapper.text()).toContain('已入库');
    expect(wrapper.text()).not.toMatch(/general_section|policy_clause|table_kv|scan_ocr|ON_RISK|AUTO|MANUAL|ACL|indexed|reviewing|general|finance|ops|admin/);
    expect(wrapper.findAll('select[aria-label="选择文档审核模式"] option').map((o) => [o.attributes('value'), o.text()]))
      .toEqual([
        ['on_risk', '发现异常时人工复核（默认）'],
        ['auto', '解析后自动入库'],
        ['manual', '全部强制人工审核'],
      ]);

    // Open access & reviewMode modal and save
    const accessBtn = wrapper.findAll('button').find((b) => b.text().includes('权限与审核'));
    await accessBtn!.trigger('click');
    expect(wrapper.get('[role="dialog"]').text()).toContain('已选：运维、管理员');
    await wrapper.find('#modal-department-select').setValue('finance');
    await wrapper.find('#modal-review-mode-select').setValue('manual');
    const saveBtn = wrapper.findAll('button').find((b) => b.text().includes('保存并同步索引'));
    await saveBtn!.trigger('click');
    await flushPromises();

    expect(patchedPayload).toEqual({
      accessRoles: ['ops', 'admin'],
      department: 'finance',
      reviewMode: 'manual',
    });

    // Open rechunk modal, trigger 409, then check forceOverwrite and succeed
    const rechunkBtn = wrapper.findAll('button').find((b) => b.text().includes('重新切片'));
    await rechunkBtn!.trigger('click');
    const confirmRechunkBtn = wrapper.findAll('button').find((b) => b.text().includes('执行重新切片'));
    await confirmRechunkBtn!.trigger('click');
    await flushPromises();

    expect(rechunkAttempts).toBe(1);
    expect(wrapper.text()).toContain('强制覆盖');

    const modalCheckboxes = wrapper.findAll('[role="dialog"] input[type="checkbox"]');
    await modalCheckboxes[0].setValue(true);
    await confirmRechunkBtn!.trigger('click');
    await flushPromises();

    expect(rechunkAttempts).toBe(2);
    expect(wrapper.text()).toContain('已从版面快照重新切片');
    expect(wrapper.text()).toContain('待审核');
    const retries = fetchMock.mock.calls.filter(([url]) => url === '/api/docs/doc-spec-1/rechunk');
    expect(retries.map(([, init]) => JSON.parse(String(init?.body)))).toEqual([
      { pipelineType: 'table_kv', forceOverwrite: false },
      { pipelineType: 'table_kv', forceOverwrite: true },
    ]);
  });

  it('handles ReviewPage quality issues acknowledgement, inline edit, and approve', async () => {
    let ackCalled = false;
    let patchCalled = false;
    let approvePayload: Record<string, unknown> | null = null;

    fetchMock.mockImplementation(async (input, init) => {
      const url = String(input);
      const method = init?.method ?? 'GET';
      if (url === '/api/docs/doc-spec-1' && method === 'GET') {
        return jsonResponse({ document: SAMPLE_DOC });
      }
      if (url.startsWith('/api/chunks?docId=doc-spec-1') && method === 'GET') {
        return jsonResponse({ items: SAMPLE_CHUNKS, total: SAMPLE_CHUNKS.length });
      }
      if (url === '/api/docs/doc-spec-1/quality' && method === 'GET') {
        return jsonResponse({ quality: SAMPLE_QUALITY });
      }
      if (url === '/api/docs/doc-spec-1/quality/issues/issue-1/ack' && method === 'POST') {
        ackCalled = true;
        return jsonResponse({
          quality: {
            ...SAMPLE_QUALITY,
            overallStatus: 'passed',
            openReviewCount: 0,
            issues: [{ ...SAMPLE_QUALITY.issues[0], status: 'acknowledged' }],
          },
        });
      }
      if (url === '/api/chunks/chunk-1' && method === 'PATCH') {
        patchCalled = true;
        return jsonResponse({ chunk: { ...SAMPLE_CHUNKS[0], needsReview: false }, requiresReindex: true });
      }
      if (url === '/api/docs/doc-spec-1/approve' && method === 'POST') {
        approvePayload = JSON.parse(String(init?.body)) as Record<string, unknown>;
        return jsonResponse({ document: { ...SAMPLE_DOC, status: 'approved' } }, 202);
      }
      if (url === '/api/docs/doc-spec-1/file') {
        return new Response('not-a-pdf', { status: 200, headers: { 'Content-Type': 'text/plain' } });
      }
      return jsonResponse({}, 404);
    });

    const router = createWorkbenchRouter(createMemoryHistory());
    await router.push('/docs/doc-spec-1/review');
    await router.isReady();

    const wrapper = mount(ReviewPage, { global: { plugins: [router] } });
    await flushPromises();

    expect(wrapper.text()).toContain('质检摘要：');
    expect(wrapper.text()).toContain('LOW_OCR_CONF');

    const ackBtn = wrapper.findAll('button').find((b) => b.text().trim() === '确认无误');
    await ackBtn!.trigger('click');
    await flushPromises();
    expect(ackCalled).toBe(true);

    const editBtn = wrapper.findAll('button').find((b) => b.text().includes('编辑正文'));
    await editBtn!.trigger('click');
    const saveEditBtn = wrapper.findAll('button').find((b) => b.text().includes('保存修订'));
    await saveEditBtn!.trigger('click');
    await flushPromises();
    expect(patchCalled).toBe(true);

    const approveBtn = wrapper.findAll('button').find((b) => b.text().includes('审核通过并索引入库'));
    await approveBtn!.trigger('click');
    await flushPromises();
    expect(approvePayload).toMatchObject({ autoIndex: true, expectedVersion: 2 });
  });

  it('renders EvalPage metrics, Judge breakdown, and partial/aborted warning banner', async () => {
    fetchMock.mockImplementation(async (input) => {
      const url = String(input);
      if (url === '/api/eval/reports') {
        return jsonResponse({
          reports: [
            {
              id: SAMPLE_EVAL_DETAIL.id,
              datasetId: SAMPLE_EVAL_DETAIL.datasetId,
              createdAt: SAMPLE_EVAL_DETAIL.createdAt,
              corpusVersion: SAMPLE_EVAL_DETAIL.corpusVersion,
              gitSha: SAMPLE_EVAL_DETAIL.gitSha,
              groups: SAMPLE_EVAL_DETAIL.groups,
            },
          ],
        });
      }
      if (url === `/api/eval/reports/${SAMPLE_EVAL_DETAIL.id}`) {
        return jsonResponse(SAMPLE_EVAL_DETAIL);
      }
      return jsonResponse({}, 404);
    });

    const wrapper = mount(EvalPage);
    await flushPromises();

    expect(wrapper.text()).toContain('当前报告为部分评测结果');
    expect(wrapper.text()).toContain('PROVIDER_TIMEOUT');
    expect(wrapper.text()).toContain('Recall@5');
    expect(wrapper.text()).toContain('MRR');
    expect(wrapper.text()).toContain('Refusal Accuracy');
    expect(wrapper.text()).not.toContain('代码版本');
    expect(wrapper.text()).toContain('B1');
    expect(wrapper.text()).toContain('q-002');
    expect(wrapper.text()).toContain('LLM-as-Judge 生成抽检对比');
    expect(wrapper.text()).toContain('FACT_LOOKUP');
    expect(wrapper.text()).toContain('正确拒答');
    expect(wrapper.find('svg[role="img"]').exists()).toBe(true);
  });

  it('routes through WorkbenchShell SPA paths and renders CitationText clicks', async () => {
    fetchMock.mockImplementation(async (input) => {
      const url = String(input);
      if (url === '/api/health') return jsonResponse(SAMPLE_HEALTH);
      if (url.startsWith('/api/docs')) return jsonResponse({ items: [SAMPLE_DOC] });
      if (url === '/api/eval/reports') return jsonResponse({ reports: [] });
      return jsonResponse({}, 404);
    });

    const router = createWorkbenchRouter(createMemoryHistory());
    await router.push('/eval');
    await router.isReady();

    const appWrapper = mount(App, { global: { plugins: [router] } });
    await flushPromises();
    expect(appWrapper.text()).toContain('企业知识问答');
    expect(appWrapper.text()).toContain('离线消融评测看板');

    const selected = vi.fn();
    const citWrapper = mount(CitationText, {
      props: {
        text: '测试结论 [1] 提及 VFD。',
        citations: [
          {
            index: 1,
            chunkId: 'chunk-1',
            docId: 'doc-spec-1',
            docName: SAMPLE_DOC.name,
            docVersion: 2,
            kind: 'table',
            snippet: '7.5 kW',
            headingPath: [],
            positions: SAMPLE_CHUNKS[0].positions,
            verification: 'verified',
            supportScore: 0.9,
          },
        ],
        termHits: [{ surface: 'VFD', term: '变频器', definition: '调频驱动', score: 1 }],
        onSelectCitation: selected,
      },
    });
    await citWrapper.find('button').trigger('click');
    expect(selected).toHaveBeenCalledTimes(1);
    expect(citWrapper.text()).toContain('术语：变频器');
  });
});
