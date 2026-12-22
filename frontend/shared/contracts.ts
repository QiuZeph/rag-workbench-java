export type DocumentStatus =
  | 'uploaded'      // 已上传落 MinIO/存储（sha256 幂等去重完成）
  | 'parsing'       // Redis 异步队列正在执行解析流水线
  | 'parsed'        // 解析+跨页表合并+双轨OCR纠错+业务切片完成，待审或待入库
  | 'reviewing'     // 人工正在审核台编辑/合并/拆分 chunk
  | 'approved'      // 审核通过，待向量化入库
  | 'indexing'      // 异步队列正在批量 Embedding + 写 ES(BM25) & Milvus(Vector)
  | 'indexed'       // 可参与默认检索
  | 'archived'      // 保留索引，仅参与显式文档检索
  | 'parse_failed'  // 解析失败（retryCount <= 3 可重试）
  | 'index_failed'; // 索引失败（可重试，无需重跑解析）

export type PipelineType =
  | 'general_section' // 通用技术/手册：标题层级递归 + 父子切片（1000/220，overlap 15%）
  | 'policy_clause'   // 制度/合同条款：按条款编号切分不腰斩，短条合并
  | 'table_kv'        // Excel/CSV/报表：合并单元格 ffill + 行转自解释 KV 句 + 跨页表合并
  | 'scan_ocr';       // 扫描件/复杂版面：云端 VLM/OCR 解析 + 双轨纠错 + 强制进入审核态

export type BBoxSpace = 'pdf_points'; // 72 dpi，原点左上，单位 pt，保留 float 不截断 int

export interface ChunkPosition {
  page: number;                                 // 1-based 页码，与 pdf.js getPage(page) 一致
  rect: [left: number, right: number, top: number, bottom: number]; // float，单位 pt
  pageSize: [width: number, height: number];    // 该页自身 pt 尺寸，支持跨页混版式 PDF
}

export type ChunkKind = 'text' | 'table' | 'equation' | 'image';

export type ChatMode = 'basic' | 'deep';
export type ReviewMode = 'auto' | 'on_risk' | 'manual';
export type QualitySeverity = 'error' | 'review' | 'warning';

export interface QualityIssue {
  id: string;
  code: string;
  severity: QualitySeverity;
  docId: string;
  docVersion: number;
  blockId?: string | null;
  chunkId?: string | null;
  page?: number | null;
  bbox?: number[] | null;
  reason: string;
  actualValue?: string | null;
  threshold?: string | null;
  suggestion: string;
  status: 'open' | 'resolved' | 'acknowledged' | string;
}

export interface DocumentQualityReport {
  docId: string;
  docVersion: number;
  parser?: string | null;
  ext: string;
  overallStatus: 'passed' | 'warning' | 'review_required' | 'error' | string;
  errorCount: number;
  reviewCount: number;
  warningCount: number;
  openReviewCount: number;
  issues: QualityIssue[];
  checkedAt: number;
  summary?: string | null;
}

export interface DocumentItem {
  id: string;
  name: string;
  ext: string;
  bytes: number;
  sha256: string;
  version: number;             // 同名文档版本管理（支持多版本演进）
  status: DocumentStatus;
  pipelineType: PipelineType;  // 4 类业务数据流水线
  parser: string | null;       // 'pdfjs-native' | 'dashscope-vlm-ocr' | 'mineru-cloud' | 'docx-struct' | 'excel-kv' | 'markdown-tree'
  chunker: string | null;
  pageCount: number | null;
  chunkCount: number;
  needsReviewCount: number;
  errorMsg: string | null;
  department?: string;
  accessRoles?: string[];
  createdAt: number;
  updatedAt: number;
  reviewMode?: ReviewMode;
  qualityStatus?: string;
  qualityIssueCount?: number;
  approvalSource?: 'auto' | 'manual' | string;
  approvedBy?: string;
  approvedAt?: number;
  layoutSnapshotKey?: string;
  qualityReportKey?: string;
  docSummary?: string | null;
  docKeywords?: string[] | null;
  enrichmentStatus?: string | null;
  enrichmentError?: string | null;
  parentDocId?: string | null;
  sourceUrl?: string | null;
}

export interface ChunkItem {
  id: string;                  // 稳定 ID（内容哈希 + ordinal，支持 diff 局部更新）
  docId: string;
  docName: string;
  ordinal: number;             // 稳定阅读顺序号
  kind: ChunkKind;
  content: string;             // 展示/检索正文（table 存 Markdown；html 放 meta.tableHtml）
  contentForEmbed: string;     // 实际送 Embedding 与 Rerank 的文本（含标题路径/表头前缀）
  parentId: string | null;     // L2 子块指向 L1 父块 ID；L1/L0 块为 null
  positions: ChunkPosition[];  // 可跨页，无坐标为 []
  headingPath: string[];
  imageUrl?: string | null;    // 绑定图片访问地址 /api/assets/{docId}/{filename}
  tokens: number;
  version: number;
  needsReview: boolean;
  meta: {
 parser?: string;
 pipelineType?: PipelineType;
 clauseNo?: string;
 tableRows?: number;
 tableSpanPages?: number[];
 tableHeaderDeduped?: boolean;
 tableHtml?: string;
    ocrFixed?: boolean;
    ocrDiffSummary?: string;
    lowConfidence?: boolean;
    sourceBlockIds?: string[];
    qualityIssueCodes?: string[];
    qualitySeverity?: QualitySeverity | string;
    sheetName?: string;
    rowStart?: number;
    rowEnd?: number;
    headerKeyMap?: Record<string, string> | null;
  };
}

export interface ParseJobStatus {
  jobId: string;
  docId: string;
  type: 'parse' | 'index';
  state: 'queued' | 'running' | 'done' | 'failed';
  stage:
 | 'upload_check'
 | 'parser_route'
 | 'table_merge'
 | 'ocr_fix'
 | 'chunking'
 | 'embedding'
 | 'es_write'
 | 'milvus_write'
 | 'done'
 | 'failed';
  progress: number;          // 0..100
  message: string;
  retryCount: number;
  startedAt: number | null;
  finishedAt: number | null;
}

export interface GlossaryTerm {
  id?: string;
  term: string;
  synonyms: string[];
  definition: string;
  contextTags: string[];
  domain: string;
  usageExample?: string;
  stopWords?: string[];
}

export interface RetrieveHit {
  chunkId: string;
  docId: string;
  docName: string;
  docVersion?: number;
  kind: ChunkKind;
  snippet: string;
  parentContent?: string;
  positions: ChunkPosition[];
  headingPath: string[];
  scores: {
 bm25?: number;
 vector?: number;
 rrf?: number;
 rerank?: number;
 final: number;
  };
}

export interface RetrievalFilters {
  accessRole?: string;
  department?: string;
  headingPath?: string[];
}

export interface RetrieveDebugResult {
  originalQuery: string;
  rewrittenQuery: string;
  expansionTerms: string[];
  termHits: Array<{ surface: string; term: string; definition: string; score: number }>;
  route: { intent: 'CONCEPT' | 'FACT_LOOKUP' | 'CHITCHAT'; needsHyde: boolean; complexity: 'fast' | 'balanced' | 'premium'; reason: string };
  hydeDoc?: string | null;
  hydeRollback?: boolean;
  relaxPass: boolean;
  bm25Top: RetrieveHit[];
  vectorTop: RetrieveHit[];
  hydeTop?: RetrieveHit[];
  cacheHit?: boolean;
  appliedFilters?: RetrievalFilters;
  rrfTop: RetrieveHit[];
  finalTop: RetrieveHit[];
  timingsMs: { route: number; glossary: number; hyde: number; bm25: number; vector: number; rrf: number; rerank: number; total: number };
}

export interface CitationItem {
  index: number;                         // 1-based，对应回答正文中的 [index]
  chunkId: string;
  docId: string;
  docName: string;
  docVersion?: number;
  kind: ChunkKind;
  snippet: string;
  headingPath: string[];
  positions: ChunkPosition[];            // 点击即高亮数据（可跨页，无坐标为 []）
  imageUrl?: string | null;
  verification: 'verified' | 'reference' | 'unverified';
  supportScore: number;                  // G3 8-gram 支撑分 0..1
}

export interface EvalGroupMetrics {
  group: 'B0' | 'B1' | 'B2' | 'B3' | 'B4' | 'B5';
  label: string;
  n: number;
  recallAt5: number;
  recallAt10: number;
  precisionAt5: number;
  mrr: number;
  ndcgAt10: number;
  hitRateAt10: number;
  p50LatencyMs: number;
  avgCitations: number;
  noCitationRate: number;
  deltaRecallAt10VsB0: number;
  refusalAccuracy?: number;       // 不可答拒答题准确率
  judgeFaithfulness?: number;     // 可选 LLM-as-Judge 抽检忠实度
  judgeRelevancy?: number;        // 可选 LLM-as-Judge 抽检相关性
  judgeCompleteness?: number;     // 可选 LLM-as-Judge 抽检回答完整性
}

export type RagMode = 'mock' | 'live';
export type DocStoreMode = 'hybrid-dual' | 'es-only';
export type ParserMode = 'auto' | 'pdfjs' | 'vlm_ocr' | 'mineru';
export interface ApiError {
  error: { code: string; message: string; retryable: boolean; details: Record<string, unknown> };
}
export interface ParseRequest {
  pipelineType?: PipelineType;
  parserMode?: ParserMode;
  enableOcrFix?: boolean;
  parentTarget?: number;
  childTarget?: number;
  overlap?: number;
  xlsxMode?: string;
  xlsxRowsPerChunk?: number;
  xlsxQuestionCol?: string;
  xlsxAnswerCol?: string;
  enableUrlSubdocs?: boolean;
}
export interface RetrieveRequest extends RetrievalFilters {
  bypassCache?: boolean;
  query: string;
  docIds?: string[];
  topK?: number;
  enableGlossary?: boolean;
  enableHyde?: boolean;
  enableRerank?: boolean;
  enableParentExpand?: boolean;
}
export interface ChatRequest extends RetrievalFilters {
  bypassCache?: boolean;
  sessionId: string;
  question: string;
  docIds?: string[];
  fastMode?: boolean;
  enableSemanticVerify?: boolean;
  mode?: ChatMode;
}
export interface SessionTurn {
  role: 'user' | 'assistant';
  text: string;
  citations?: CitationItem[];
  at: number;
}
export interface SessionState {
  sessionId: string;
  turns: SessionTurn[];
  resolvedQuery: string;
  entities: Record<string, string>;
  filters: { docIds?: string[]; headingPath?: string[]; dateRange?: [string, string] };
  lastCitations: CitationItem[];
  hydeCache?: { query: string; doc: string; at: number };
}
export type EvidenceLevel = 'normal' | 'weak' | 'refused';
export type GateResult = 'pass' | 'fail' | 'skipped';
export interface Verification {
  degradeLevel: 'normal' | 'weak_evidence' | 'partial_unverified' | 'refused';
  gates: { g1Retrieval: GateResult; g2Citation: GateResult; g3StringMatch: GateResult; g4Semantic: GateResult };
  notice: string | null;
}
export type ChatEvent =
  | { type: 'meta'; route: RetrieveDebugResult['route']; resolvedQuery: string; termHits: RetrieveDebugResult['termHits']; hydeDoc?: string | null; hydeRollback?: boolean; cacheHit?: boolean; appliedFilters?: RetrievalFilters }
  | { type: 'stage'; stage: string; round: number; totalSlots: number; coveredSlots: number; evidenceCount: number; message?: string; terminationReason?: string; degraded?: boolean; detail?: Record<string, unknown> }
  | { type: 'retrieval'; evidenceLevel: EvidenceLevel; relaxPass: boolean; bm25Count: number; vectorCount: number; topHits: RetrieveHit[]; hydeCount?: number; cacheHit?: boolean }
  | { type: 'token'; delta: string }
  | { type: 'citations'; items: CitationItem[] }
  | ({ type: 'verification' } & Verification)
  | { type: 'error'; code: string; message: string }
  | { type: 'done'; turnId: string; timingsMs: { retrieve: number; generate: number; verify: number; total: number } };
export type EvalGroup = EvalGroupMetrics['group'];
export interface EvalReportSummary {
  id: string;
  datasetId: string;
  createdAt: number;
  corpusVersion: string;
  gitSha: string;
  groups: EvalGroup[];
}
export interface EvalQuestionDiff {
  questionId: string;
  query: string;
  group: EvalGroup;
  retrievedIds: string[];
  goldChunkIds: string[];
  recallAt10: number;
  docRecallAt10?: number;
  deltaRecallAt10VsB0: number;
  latencyMs: number;
  refused?: boolean;
}
export interface EvalReportDetail extends EvalReportSummary {
  metrics: EvalGroupMetrics[];
  questions: EvalQuestionDiff[];
  models: { embedding: string; embeddingDimensions: number; rerank: string; llm: string };
  judgeSamples?: Array<{ questionId: string; group: EvalGroup; faithfulness: number; relevancy: number; completeness?: number }>;
  datasetVersion?: string;
  subsets?: Array<{ group: EvalGroup; subset: 'FACT_LOOKUP' | 'HYDE_ELIGIBLE' | 'GLOSSARY' | 'MULTI_CLAUSE'; n: number; recallAt10: number; deltaRecallAt10VsB0: number }>;
  partial?: boolean;
  abortCode?: string | null;
  abortedGroup?: EvalGroup | null;
  abortedQuestionId?: string | null;
}

