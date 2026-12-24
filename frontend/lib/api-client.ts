import type {
  ApiError,
  ChatEvent,
  ChatRequest,
  ChunkItem,
  ChunkKind,
  DocStoreMode,
  DocumentItem,
  DocumentQualityReport,
  DocumentStatus,
  EvalGroup,
  EvalReportDetail,
  EvalReportSummary,
  GlossaryTerm,
  ParseJobStatus,
  ParseRequest,
  PipelineType,
  RagMode,
  ReviewMode,
  RetrievalFilters,
  RetrieveDebugResult,
  RetrieveRequest,
  SessionState,
  SessionTurn,
} from '@/shared/contracts';

export type ChatMetaEvent = Extract<ChatEvent, { type: 'meta' }>;
export type ChatRetrievalEvent = Extract<ChatEvent, { type: 'retrieval' }>;

export interface UploadDocumentOptions {
  pipelineType?: PipelineType;
  department?: string;
  accessRoles?: string[];
  reviewMode?: ReviewMode;
}

export interface UpdateDocumentAccessBody {
  department?: string;
  accessRoles?: string[];
  reviewMode?: ReviewMode;
}

export interface HealthResponse {
  status: 'ready' | 'degraded';
  mode: RagMode;
  docStoreMode: DocStoreMode;
  services: {
    mysql: boolean;
    redis: boolean;
    elasticsearch: boolean;
    milvus: boolean;
    minio: boolean;
  };
  models: {
    fast: string;
    balanced: string;
    premium: string;
    embed: string;
    rerank: string;
    vlmOcr: string;
  };
  indexedChunks: number;
}

export interface SessionScopeOptions {
  accessRole?: string;
  department?: string;
}

export interface SessionSummary {
  sessionId: string;
  title: string;
  updatedAt: number;
  turnCount: number;
}

export interface SessionDetail {
  sessionId: string;
  state: SessionState;
  turns: SessionTurn[];
}

export class ApiClientError extends Error {
  readonly status: number;
  readonly code: string;
  readonly retryable: boolean;
  readonly details: Record<string, unknown>;

  constructor(
    status: number,
    code: string,
    message: string,
    retryable = false,
    details: Record<string, unknown> = {},
  ) {
    super(message);
    this.name = 'ApiClientError';
    this.status = status;
    this.code = code;
    this.retryable = retryable;
    this.details = details;
  }
}

async function parseError(res: Response): Promise<ApiClientError> {
  const fallbackMessage = `请求失败（HTTP ${res.status}）`;
  try {
    const body = (await res.json()) as Partial<ApiError> & {
      message?: unknown;
      error?: ApiError['error'] | string;
    };
    if (body?.error && typeof body.error === 'object' && body.error.message) {
      return new ApiClientError(
        res.status,
        body.error.code || 'API_ERROR',
        body.error.message,
        Boolean(body.error.retryable),
        body.error.details ?? {},
      );
    }
    if (typeof body?.message === 'string' && body.message.trim()) {
      return new ApiClientError(
        res.status,
        typeof body.error === 'string' && body.error ? body.error : 'HTTP_ERROR',
        body.message,
        res.status >= 500,
      );
    }
  } catch {
    // Response is not JSON; fall back to HTTP status
  }
  return new ApiClientError(res.status, 'HTTP_ERROR', fallbackMessage, res.status >= 500);
}

export async function fetchBackend(url: string, init?: RequestInit): Promise<Response> {
  try {
    return await fetch(url, init);
  } catch (error) {
    if (init?.signal?.aborted || !(error instanceof TypeError)) throw error;
    throw new ApiClientError(0, 'NETWORK_ERROR', '连接后端服务失败，请稍后重试', true);
  }
}

async function requestJson<T>(url: string, init?: RequestInit): Promise<T> {
  const res = await fetchBackend(url, {
    cache: 'no-store',
    ...init,
    headers: {
      ...(init?.body && !(init.body instanceof FormData)
        ? { 'Content-Type': 'application/json' }
        : {}),
      ...init?.headers,
    },
  });
  if (!res.ok) {
    throw await parseError(res);
  }
  if (res.status === 204) {
    return undefined as T;
  }
  return (await res.json()) as T;
}

function buildQuery(params: Record<string, string | boolean | undefined | null>): string {
  const qs = new URLSearchParams();
  for (const [k, v] of Object.entries(params)) {
    if (v !== undefined && v !== null && v !== '') {
      qs.set(k, String(v));
    }
  }
  const str = qs.toString();
  return str ? `?${str}` : '';
}

// --- Health ---

export function getHealth(signal?: AbortSignal): Promise<HealthResponse> {
  return requestJson<HealthResponse>('/api/health', { signal });
}

// --- Documents & Async Ingestion ---

export function listDocuments(
  filters?: {
    status?: DocumentStatus;
    pipelineType?: PipelineType;
    reviewMode?: ReviewMode;
    qualityStatus?: string;
    q?: string;
  },
  signal?: AbortSignal,
): Promise<{ items: DocumentItem[] }> {
  const query = buildQuery({
    status: filters?.status,
    pipelineType: filters?.pipelineType,
    reviewMode: filters?.reviewMode,
    qualityStatus: filters?.qualityStatus,
    q: filters?.q,
  });
  return requestJson<{ items: DocumentItem[] }>(`/api/docs${query}`, { signal });
}

function sanitizeFilters(
  filters: RetrievalFilters & { bypassCache?: boolean },
): RetrievalFilters & { bypassCache?: boolean } {
  const result: RetrievalFilters & { bypassCache?: boolean } = {};
  const accessRole = filters.accessRole?.trim();
  if (accessRole) {
    result.accessRole = accessRole;
  }
  const department = filters.department?.trim();
  if (department) {
    result.department = department;
  }
  const headingPath = filters.headingPath?.map((h) => h.trim()).filter(Boolean);
  if (headingPath && headingPath.length > 0) {
    result.headingPath = headingPath;
  }
  if (filters.bypassCache !== undefined) {
    result.bypassCache = filters.bypassCache;
  }
  return result;
}

export function uploadDocument(
  file: File,
  pipelineTypeOrOptions?: PipelineType | UploadDocumentOptions,
  accessOptions?: UpdateDocumentAccessBody,
): Promise<{ document: DocumentItem; deduplicated: boolean }> {
  const formData = new FormData();
  formData.append('file', file);

  const pipelineType =
    typeof pipelineTypeOrOptions === 'string'
      ? pipelineTypeOrOptions
      : pipelineTypeOrOptions?.pipelineType;
  const department = (
    typeof pipelineTypeOrOptions === 'object'
      ? pipelineTypeOrOptions?.department
      : accessOptions?.department
  )?.trim();
  const rawAccessRoles =
    typeof pipelineTypeOrOptions === 'object'
      ? pipelineTypeOrOptions?.accessRoles
      : accessOptions?.accessRoles;
  const accessRoles = rawAccessRoles?.map((role) => role.trim()).filter(Boolean);

  const reviewMode =
    typeof pipelineTypeOrOptions === 'object'
      ? pipelineTypeOrOptions?.reviewMode
      : accessOptions?.reviewMode;

  if (pipelineType) {
    formData.append('pipelineType', pipelineType);
  }
  if (department) {
    formData.append('department', department);
  }
  if (accessRoles && accessRoles.length > 0) {
    formData.append('accessRoles', JSON.stringify(accessRoles));
  }
  if (reviewMode) {
    formData.append('reviewMode', reviewMode);
  }
  return requestJson<{ document: DocumentItem; deduplicated: boolean }>('/api/docs', {
    method: 'POST',
    body: formData,
  });
}

export function updateDocumentAccess(
  docId: string,
  body: UpdateDocumentAccessBody,
): Promise<{ document: DocumentItem; syncedChunks: number }> {
  const payload: UpdateDocumentAccessBody = {};
  if (body.department !== undefined) {
    const trimmed = body.department.trim();
    if (trimmed) {
      payload.department = trimmed;
    }
  }
  if (body.accessRoles !== undefined) {
    payload.accessRoles = body.accessRoles.map((role) => role.trim()).filter(Boolean);
  }
  if (body.reviewMode !== undefined) {
    payload.reviewMode = body.reviewMode;
  }
  return requestJson<{ document: DocumentItem; syncedChunks: number }>(
    `/api/docs/${encodeURIComponent(docId)}`,
    {
      method: 'PATCH',
      body: JSON.stringify(payload),
    },
  );
}

export function getDocument(id: string, signal?: AbortSignal): Promise<{ document: DocumentItem }> {
  return requestJson<{ document: DocumentItem }>(`/api/docs/${encodeURIComponent(id)}`, { signal });
}

export function deleteDocument(id: string): Promise<void> {
  return requestJson<void>(`/api/docs/${encodeURIComponent(id)}`, { method: 'DELETE' });
}

export function getDocumentFileUrl(id: string): string {
  return `/api/docs/${encodeURIComponent(id)}/file`;
}

export function getDocumentAssetUrl(docId: string, file: string): string {
  return `/api/assets/${encodeURIComponent(docId)}/${encodeURIComponent(file)}`;
}

export function getDocumentLayout(
  id: string,
  signal?: AbortSignal,
): Promise<{ layout: Record<string, unknown> }> {
  return requestJson<{ layout: Record<string, unknown> }>(
    `/api/docs/${encodeURIComponent(id)}/layout`,
    { signal },
  );
}

export function updateDocumentEnrichment(
  id: string,
  body: { summary?: string; keywords?: string[]; retry?: boolean },
): Promise<{ document: DocumentItem }> {
  return requestJson<{ document: DocumentItem }>(
    `/api/docs/${encodeURIComponent(id)}/enrichment`,
    {
      method: 'POST',
      body: JSON.stringify(body),
    },
  );
}

export function parseDocument(
  id: string,
  options: ParseRequest = {},
): Promise<{ jobId: string; status: 'parsing' }> {
  return requestJson<{ jobId: string; status: 'parsing' }>(
    `/api/docs/${encodeURIComponent(id)}/parse`,
    {
      method: 'POST',
      body: JSON.stringify(options),
    },
  );
}

export function getDocumentJob(
  id: string,
  signal?: AbortSignal,
): Promise<{ job: ParseJobStatus | null }> {
  return requestJson<{ job: ParseJobStatus | null }>(
    `/api/docs/${encodeURIComponent(id)}/job`,
    { signal },
  );
}

export function approveDocument(
  id: string,
  autoIndex = true,
  options?: { expectedVersion?: number; operator?: string },
): Promise<{ document: DocumentItem; jobId?: string }> {
  return requestJson<{ document: DocumentItem; jobId?: string }>(
    `/api/docs/${encodeURIComponent(id)}/approve`,
    {
      method: 'POST',
      body: JSON.stringify({
        autoIndex,
        ...(options?.expectedVersion !== undefined ? { expectedVersion: options.expectedVersion } : {}),
        ...(options?.operator ? { operator: options.operator } : {}),
      }),
    },
  );
}

export function rechunkDocument(
  id: string,
  options: ParseRequest & { forceOverwrite?: boolean } = {},
): Promise<{ document: DocumentItem; quality: DocumentQualityReport; chunks: ChunkItem[]; jobId?: string | null }> {
  return requestJson<{ document: DocumentItem; quality: DocumentQualityReport; chunks: ChunkItem[]; jobId?: string | null }>(
    `/api/docs/${encodeURIComponent(id)}/rechunk`,
    {
      method: 'POST',
      body: JSON.stringify(options),
    },
  );
}

export function getDocumentQuality(
  id: string,
  signal?: AbortSignal,
): Promise<{ quality: DocumentQualityReport }> {
  return requestJson<{ quality: DocumentQualityReport }>(
    `/api/docs/${encodeURIComponent(id)}/quality`,
    { signal },
  );
}

export function recheckDocumentQuality(
  id: string,
): Promise<{ quality: DocumentQualityReport }> {
  return requestJson<{ quality: DocumentQualityReport }>(
    `/api/docs/${encodeURIComponent(id)}/quality/recheck`,
    { method: 'POST' },
  );
}

export function acknowledgeQualityIssue(
  docId: string,
  issueId: string,
  operator?: string,
): Promise<{ quality: DocumentQualityReport }> {
  return requestJson<{ quality: DocumentQualityReport }>(
    `/api/docs/${encodeURIComponent(docId)}/quality/issues/${encodeURIComponent(issueId)}/ack`,
    {
      method: 'POST',
      body: JSON.stringify(operator ? { operator } : {}),
    },
  );
}

export function reindexDocument(
  id: string,
  chunkIds?: string[],
): Promise<{ jobId: string; status: 'indexing' }> {
  return requestJson<{ jobId: string; status: 'indexing' }>(
    `/api/docs/${encodeURIComponent(id)}/reindex`,
    {
      method: 'POST',
      body: JSON.stringify(chunkIds?.length ? { chunkIds } : {}),
    },
  );
}

// --- Chunks & Review Workbench ---

export function listChunks(
  filters?: {
    docId?: string;
    kind?: ChunkKind;
    needsReview?: boolean;
    level?: 'parent' | 'child' | 'all';
    page?: number;
    issueCode?: string;
    sort?: 'risk' | 'ordinal';
  },
  signal?: AbortSignal,
): Promise<{ items: ChunkItem[]; total: number }> {
  const query = buildQuery({
    docId: filters?.docId,
    kind: filters?.kind,
    needsReview: filters?.needsReview,
    level: filters?.level,
    page: filters?.page !== undefined ? String(filters.page) : undefined,
    issueCode: filters?.issueCode,
    sort: filters?.sort,
  });
  return requestJson<{ items: ChunkItem[]; total: number }>(`/api/chunks${query}`, { signal });
}

export function patchChunk(
  id: string,
  patch: {
    content?: string;
    headingPath?: string[];
    needsReview?: boolean;
    reason?: string;
  },
): Promise<{ chunk: ChunkItem; requiresReindex: boolean }> {
  return requestJson<{ chunk: ChunkItem; requiresReindex: boolean }>(
    `/api/chunks/${encodeURIComponent(id)}`,
    {
      method: 'PATCH',
      body: JSON.stringify(patch),
    },
  );
}

export function mergeChunks(payload: {
  docId: string;
  chunkIds: string[];
  reason?: string;
}): Promise<{ mergedChunk: ChunkItem; deletedIds: string[] }> {
  return requestJson<{ mergedChunk: ChunkItem; deletedIds: string[] }>('/api/chunks/merge', {
    method: 'POST',
    body: JSON.stringify(payload),
  });
}

export function splitChunk(payload: {
  chunkId: string;
  splitOffset: number;
  reason?: string;
}): Promise<{ chunks: [ChunkItem, ChunkItem] }> {
  return requestJson<{ chunks: [ChunkItem, ChunkItem] }>('/api/chunks/split', {
    method: 'POST',
    body: JSON.stringify(payload),
  });
}

export function reparseChunk(
  id: string,
  options: { parserMode?: 'vlm_ocr' | 'mineru' | 'pdfjs'; dpi?: number } = {},
): Promise<{ jobId: string }> {
  return requestJson<{ jobId: string }>(`/api/chunks/${encodeURIComponent(id)}/reparse`, {
    method: 'POST',
    body: JSON.stringify(options),
  });
}

// --- Retrieval Debug & Glossary ---

export function retrieveDebug(
  payload: RetrieveRequest,
  signal?: AbortSignal,
): Promise<RetrieveDebugResult> {
  const { accessRole, department, headingPath, bypassCache, ...rest } = payload;
  const body: RetrieveRequest = {
    ...rest,
    ...sanitizeFilters({ accessRole, department, headingPath, bypassCache }),
  };
  return requestJson<RetrieveDebugResult>('/api/retrieve/debug', {
    method: 'POST',
    body: JSON.stringify(body),
    signal,
  });
}

export const debugRetrieve = retrieveDebug;

export function listGlossary(
  domain?: string,
  signal?: AbortSignal,
): Promise<{ items: GlossaryTerm[] }> {
  const query = buildQuery({ domain });
  return requestJson<{ items: GlossaryTerm[] }>(`/api/glossary${query}`, { signal });
}

export function saveGlossaryTerm(term: GlossaryTerm): Promise<{ item: GlossaryTerm }> {
  return requestJson<{ item: GlossaryTerm }>('/api/glossary', {
    method: 'POST',
    body: JSON.stringify(term),
  });
}

// --- Sessions & SSE Chat ---

const CLIENT_ID_STORAGE_KEY = 'rag-workbench:client-id';
const CLIENT_ID_PATTERN = /^[A-Za-z0-9_-]{8,64}$/;
let fallbackClientId: string | null = null;

function generateClientId(): string {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return crypto.randomUUID();
  }
  const rand = () => Math.random().toString(36).slice(2, 10);
  return `c-${Date.now().toString(36)}-${rand()}${rand()}`;
}

export function getClientId(): string | null {
  if (typeof window === 'undefined') return null;
  try {
    const storage = window.localStorage;
    if (storage) {
      const existing = storage.getItem(CLIENT_ID_STORAGE_KEY)?.trim() ?? '';
      if (CLIENT_ID_PATTERN.test(existing)) {
        return existing;
      }
      const created = generateClientId();
      storage.setItem(CLIENT_ID_STORAGE_KEY, created);
      return created;
    }
  } catch {
    // Restricted storage fallback: isolate per tab in memory
  }
  if (!fallbackClientId) {
    fallbackClientId = generateClientId();
  }
  return fallbackClientId;
}

function clientHeaders(): Record<string, string> {
  const id = getClientId();
  return id ? { 'X-Client-Id': id } : {};
}

function extractSessionOptions(
  signalOrOptions?: AbortSignal | (SessionScopeOptions & { signal?: AbortSignal }),
): { signal?: AbortSignal; accessRole?: string; department?: string } {
  if (!signalOrOptions) return {};
  if (typeof AbortSignal !== 'undefined' && signalOrOptions instanceof AbortSignal) {
    return { signal: signalOrOptions };
  }
  const opts = signalOrOptions as SessionScopeOptions & { signal?: AbortSignal };
  const department = opts.department && opts.department !== 'all' ? opts.department.trim() : undefined;
  const accessRole = opts.accessRole?.trim() || undefined;
  return {
    signal: opts.signal,
    accessRole,
    department: department || undefined,
  };
}

export function createSession(payload?: {
  docIds?: string[];
  title?: string;
  accessRole?: string;
  department?: string;
}): Promise<{ sessionId: string; createdAt: number }> {
  const body: Record<string, unknown> = {};
  if (payload?.title?.trim()) body.title = payload.title.trim();
  if (payload?.docIds && payload.docIds.length > 0) body.docIds = payload.docIds;
  if (payload?.accessRole?.trim()) body.accessRole = payload.accessRole.trim();
  if (payload?.department && payload.department !== 'all' && payload.department.trim()) {
    body.department = payload.department.trim();
  }
  return requestJson<{ sessionId: string; createdAt: number }>('/api/sessions', {
    method: 'POST',
    headers: clientHeaders(),
    body: JSON.stringify(body),
  });
}

export function listSessions(
  signalOrOptions?: AbortSignal | (SessionScopeOptions & { signal?: AbortSignal }),
): Promise<{ items: SessionSummary[] }> {
  const { signal, accessRole, department } = extractSessionOptions(signalOrOptions);
  const query = buildQuery({ accessRole, department });
  return requestJson<{ items: SessionSummary[] }>(`/api/sessions${query}`, {
    signal,
    headers: clientHeaders(),
  });
}

export function getSession(
  id: string,
  signalOrOptions?: AbortSignal | (SessionScopeOptions & { signal?: AbortSignal }),
): Promise<SessionDetail> {
  const { signal, accessRole, department } = extractSessionOptions(signalOrOptions);
  const query = buildQuery({ accessRole, department });
  return requestJson<SessionDetail>(`/api/sessions/${encodeURIComponent(id)}${query}`, {
    signal,
    headers: clientHeaders(),
  });
}

export function deleteSession(id: string, options?: SessionScopeOptions): Promise<void> {
  const { accessRole, department } = extractSessionOptions(options);
  const query = buildQuery({ accessRole, department });
  return requestJson<void>(`/api/sessions/${encodeURIComponent(id)}${query}`, {
    method: 'DELETE',
    headers: clientHeaders(),
  });
}

const KNOWN_CHAT_EVENTS = new Set<ChatEvent['type']>([
  'meta',
  'stage',
  'retrieval',
  'token',
  'citations',
  'verification',
  'error',
  'done',
]);

export function parseSseFrame(frame: string): ChatEvent | null {
  const lines = frame.split('\n');
  let eventName = '';
  const dataLines: string[] = [];

  for (const rawLine of lines) {
    if (!rawLine || rawLine.startsWith(':')) continue;
    const colonIdx = rawLine.indexOf(':');
    const field = colonIdx === -1 ? rawLine : rawLine.slice(0, colonIdx);
    const rawValue = colonIdx === -1 ? '' : rawLine.slice(colonIdx + 1);
    const value = rawValue.startsWith(' ') ? rawValue.slice(1) : rawValue;

    if (field === 'event') {
      eventName = value.trim();
    } else if (field === 'data') {
      dataLines.push(value);
    }
  }

  if (dataLines.length === 0) return null;
  const payload = dataLines.join('\n').trim();
  if (!payload) return null;

  try {
    const parsed = JSON.parse(payload) as Record<string, unknown>;
    const parsedType = typeof parsed.type === 'string' && parsed.type ? parsed.type : eventName;
    const resolvedType = parsedType as ChatEvent['type'];
    if (!KNOWN_CHAT_EVENTS.has(resolvedType)) {
      return null; // Tolerate unknown event types per v1.1 contract
    }
    if (resolvedType === 'meta') {
      const metaEvent: ChatMetaEvent = {
        ...(parsed as unknown as ChatMetaEvent),
        type: 'meta',
        cacheHit: typeof parsed.cacheHit === 'boolean' ? parsed.cacheHit : undefined,
        appliedFilters:
          parsed.appliedFilters && typeof parsed.appliedFilters === 'object'
            ? (parsed.appliedFilters as RetrievalFilters)
            : undefined,
      };
      return metaEvent;
    }
    if (resolvedType === 'retrieval') {
      const retrievalEvent: ChatRetrievalEvent = {
        ...(parsed as unknown as ChatRetrievalEvent),
        type: 'retrieval',
        hydeCount: typeof parsed.hydeCount === 'number' ? parsed.hydeCount : undefined,
        cacheHit: typeof parsed.cacheHit === 'boolean' ? parsed.cacheHit : undefined,
      };
      return retrievalEvent;
    }
    if (resolvedType === 'stage') {
      return {
        ...parsed,
        type: 'stage',
        stage: typeof parsed.stage === 'string' ? parsed.stage : '',
        round: typeof parsed.round === 'number' ? parsed.round : 0,
        totalSlots: typeof parsed.totalSlots === 'number' ? parsed.totalSlots : 0,
        coveredSlots: typeof parsed.coveredSlots === 'number' ? parsed.coveredSlots : 0,
        evidenceCount: typeof parsed.evidenceCount === 'number' ? parsed.evidenceCount : 0,
      } as ChatEvent;
    }
    if (resolvedType === 'token') {
      const delta =
        typeof parsed.delta === 'string'
          ? parsed.delta
          : typeof parsed.text === 'string'
            ? parsed.text
            : '';
      return { ...parsed, type: 'token', delta } as ChatEvent;
    }
    return { ...parsed, type: resolvedType } as ChatEvent;
  } catch {
    return null;
  }
}

export async function streamChat(
  request: ChatRequest,
  options: {
    onEvent: (event: ChatEvent) => void;
    signal?: AbortSignal;
  },
): Promise<void> {
  const { accessRole, department, headingPath, bypassCache, ...rest } = request;
  const body: ChatRequest = {
    ...rest,
    ...sanitizeFilters({ accessRole, department, headingPath, bypassCache }),
  };
  const res = await fetchBackend('/api/chat', {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      Accept: 'text/event-stream',
      ...clientHeaders(),
    },
    body: JSON.stringify(body),
    signal: options.signal,
  });

  if (!res.ok) {
    throw await parseError(res);
  }
  if (!res.body) {
    throw new ApiClientError(500, 'EMPTY_STREAM', '响应流为空，无法读取问答内容。', true);
  }

  const reader = res.body.getReader();
  const decoder = new TextDecoder('utf-8');
  let buffer = '';

  try {
    while (true) {
      const { value, done } = await reader.read();
      if (done) break;
      buffer += decoder.decode(value, { stream: true }).replace(/\r\n/g, '\n');

      let boundary = buffer.indexOf('\n\n');
      while (boundary !== -1) {
        const frame = buffer.slice(0, boundary);
        buffer = buffer.slice(boundary + 2);
        const event = parseSseFrame(frame);
        if (event) {
          options.onEvent(event);
        }
        boundary = buffer.indexOf('\n\n');
      }
    }

    buffer += decoder.decode().replace(/\r\n/g, '\n');
    if (buffer.trim()) {
      const trailing = parseSseFrame(buffer);
      if (trailing) {
        options.onEvent(trailing);
      }
    }
  } finally {
    reader.releaseLock();
  }
}

// --- Offline Evaluation ---

export function listEvalReports(
  signal?: AbortSignal,
): Promise<{ reports: EvalReportSummary[] }> {
  return requestJson<{ reports: EvalReportSummary[] }>('/api/eval/reports', { signal });
}

export function getEvalReport(id: string, signal?: AbortSignal): Promise<EvalReportDetail> {
  return requestJson<EvalReportDetail>(`/api/eval/reports/${encodeURIComponent(id)}`, { signal });
}

export function runEval(payload: {
  datasetId?: string;
  groups?: EvalGroup[];
  enableJudgeSample?: boolean;
}): Promise<{ evalJobId: string }> {
  return requestJson<{ evalJobId: string }>('/api/eval/run', {
    method: 'POST',
    body: JSON.stringify(payload),
  });
}
