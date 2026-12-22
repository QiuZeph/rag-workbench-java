import type {
  ChunkKind,
  ChunkPosition,
  DocumentStatus,
  ParseJobStatus,
  PipelineType,
  ReviewMode,
} from '@/shared/contracts';

export const REVIEW_MODE_META: Record<ReviewMode, { label: string; shortLabel: string; description: string }> = {
  auto: {
    label: 'AUTO 自动入库',
    shortLabel: 'AUTO 自动',
    description: '通过严重错误校验后自动向量化入库（高风险部门/关键词仍强制人工审核）',
  },
  on_risk: {
    label: 'ON_RISK 异常审核（默认）',
    shortLabel: 'ON_RISK 异常审',
    description: '正常文档自动入库，存在质量风险的文档进入人工审核台',
  },
  manual: {
    label: 'MANUAL 强制审核',
    shortLabel: 'MANUAL 强审',
    description: '所有文档须经人工复核批准后才允许发布入库',
  },
};

export const QUALITY_STATUS_META: Record<string, { label: string; tone: 'success' | 'warn' | 'danger' | 'neutral' }> = {
  passed: { label: '质检通过', tone: 'success' },
  warning: { label: '一般警告', tone: 'warn' },
  review_required: { label: '待人工复核', tone: 'warn' },
  error: { label: '严重错误', tone: 'danger' },
};

export const ENRICHMENT_STATUS_META: Record<string, { label: string; tone: 'success' | 'info' | 'warn' | 'danger' | 'neutral' }> = {
  completed: { label: '摘要已生成', tone: 'success' },
  done: { label: '摘要已生成', tone: 'success' },
  running: { label: '摘要生成中', tone: 'info' },
  pending: { label: '待生成摘要', tone: 'neutral' },
  failed: { label: '摘要失败', tone: 'danger' },
  skipped: { label: '未启用摘要', tone: 'neutral' },
};

export const AGENTIC_STAGE_LABEL: Record<string, string> = {
  plan: '规划拆解 & 槽位构建',
  prefetch: '首轮有界预检索',
  research: '槽位定向调研',
  draft: '内部断言草稿',
  sca: '充分性与冲突审查 (SCA)',
  rewrite: '缺口查询改写',
  answer: '核验引用合成',
  degraded: '规划失败安全降级',
};

export function formatBytes(bytes: number): string {
  if (!Number.isFinite(bytes) || bytes < 0) return '0 B';
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(2)} MB`;
}

export function formatTimestamp(ms: number | null | undefined): string {
  if (!ms || !Number.isFinite(ms)) return '—';
  const date = new Date(ms);
  const pad = (n: number) => String(n).padStart(2, '0');
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())} ${pad(date.getHours())}:${pad(date.getMinutes())}`;
}

export function formatShortTime(ms: number | null | undefined): string {
  if (!ms || !Number.isFinite(ms)) return '—';
  const date = new Date(ms);
  const pad = (n: number) => String(n).padStart(2, '0');
  return `${pad(date.getHours())}:${pad(date.getMinutes())}:${pad(date.getSeconds())}`;
}

export function formatPercent(value: number | undefined | null, digits = 1): string {
  if (value === undefined || value === null || !Number.isFinite(value)) return '—';
  return `${(value * 100).toFixed(digits)}%`;
}

export function formatSignedDelta(value: number | undefined | null, digits = 1): string {
  if (value === undefined || value === null || !Number.isFinite(value)) return '—';
  const pct = (value * 100).toFixed(digits);
  if (value > 0.0005) return `+${pct}%`;
  if (value < -0.0005) return `${pct}%`;
  return `0.0%`;
}

export function formatLatencyMs(ms: number | undefined | null): string {
  if (ms === undefined || ms === null || !Number.isFinite(ms)) return '—';
  if (ms >= 10) return `${Math.round(ms)} ms`;
  if (ms > 0) return `${ms.toFixed(1)} ms`;
  return '0 ms';
}

export const DEPARTMENT_OPTIONS = [
  { value: 'general', label: '通用（general）', shortLabel: '通用' },
  { value: 'finance', label: '财务（finance）', shortLabel: '财务' },
  { value: 'ops', label: '运维（ops）', shortLabel: '运维' },
  { value: 'legal', label: '法务（legal）', shortLabel: '法务' },
] as const;

export const DOCUMENT_ROLE_OPTIONS = [
  { value: 'all', label: '全员（all）', shortLabel: 'all' },
  { value: 'finance', label: '财务（finance）', shortLabel: 'finance' },
  { value: 'ops', label: '运维（ops）', shortLabel: 'ops' },
  { value: 'admin', label: '管理员（admin）', shortLabel: 'admin' },
] as const;

export const QUERY_ROLE_OPTIONS = [
  { value: 'admin', label: '管理员（admin）', shortLabel: 'admin' },
  { value: 'ops', label: '运维（ops）', shortLabel: 'ops' },
  { value: 'finance', label: '财务（finance）', shortLabel: 'finance' },
  { value: 'guest', label: '访客（guest）', shortLabel: 'guest' },
] as const;

export const DEPARTMENT_SHORT_LABEL: Record<string, string> = {
  all: '全部部门',
  general: '通用',
  finance: '财务',
  ops: '运维',
  legal: '法务',
};

export const ROLE_SHORT_LABEL: Record<string, string> = {
  all: '全员',
  admin: '管理员',
  ops: '运维',
  finance: '财务',
  guest: '访客',
};

export const SUBSET_META: Record<string, { label: string; description: string }> = {
  FACT_LOOKUP: { label: '事实精准检索', description: '参数、数值、单点条款查证' },
  HYDE_ELIGIBLE: { label: '概念与故障排查', description: '适合 HyDE 假设文档语义桥接' },
  GLOSSARY: { label: '领域术语改写', description: '黑话、缩写与专有名词命中' },
  MULTI_CLAUSE: { label: '跨条款综合问答', description: '多条款交叉与父块完整上下文' },
};

export const ACCESS_ROLE_PATTERN = /^[A-Za-z0-9_-]{1,64}$/;

export function normalizeDocDepartment(department?: string | null): string {
  const trimmed = department?.trim();
  return trimmed ? trimmed : 'general';
}

export function normalizeDocRoles(accessRoles?: string[] | null): string[] {
  const cleaned = (accessRoles ?? []).map((r) => r.trim()).filter(Boolean);
  return cleaned.length > 0 ? cleaned : ['all'];
}

export function parseHeadingKeywords(raw: string): string[] {
  return raw
    .split(/[,，、\n]+/)
    .map((part) => part.trim())
    .filter(Boolean);
}

export interface StatusMeta {
  label: string;
  tone: 'neutral' | 'info' | 'warn' | 'success' | 'danger';
}

export const DOCUMENT_STATUS_META: Record<DocumentStatus, StatusMeta> = {
  uploaded: { label: '已上传', tone: 'neutral' },
  parsing: { label: '解析中', tone: 'info' },
  parsed: { label: '待审核', tone: 'warn' },
  reviewing: { label: '审核中', tone: 'warn' },
  approved: { label: '已批准', tone: 'info' },
  indexing: { label: '索引中', tone: 'info' },
  indexed: { label: '已入库', tone: 'success' },
  archived: { label: '已归档', tone: 'neutral' },
  parse_failed: { label: '解析失败', tone: 'danger' },
  index_failed: { label: '索引失败', tone: 'danger' },
};

export interface PipelineMeta {
  label: string;
  shortLabel: string;
  description: string;
}

export const PIPELINE_META: Record<PipelineType, PipelineMeta> = {
  general_section: {
    label: '通用章节流水线',
    shortLabel: '通用章节',
    description: '按标题层级递归切分，父子块（1000/220）保留 15% 重叠',
  },
  policy_clause: {
    label: '制度条款流水线',
    shortLabel: '制度条款',
    description: '按条款编号整条切分不腰斩，自动合并零散短条',
  },
  table_kv: {
    label: '表格键值流水线',
    shortLabel: '表格报表',
    description: '合并单元格填充、行转自解释 KV 句与跨页表头去重',
  },
  scan_ocr: {
    label: '扫描 OCR 流水线',
    shortLabel: '扫描 OCR',
    description: '云端 VLM/OCR 版面解析、双轨纠错并强制进入审核态',
  },
};

export const CHUNK_KIND_LABEL: Record<ChunkKind, string> = {
  text: '正文',
  table: '表格',
  equation: '公式',
  image: '图像',
};

export const JOB_STAGE_LABEL: Record<ParseJobStatus['stage'], string> = {
  upload_check: '校验原文件',
  parser_route: '版面解析路由',
  table_merge: '跨页表合并',
  ocr_fix: '双轨 OCR 纠错',
  chunking: '业务切片',
  embedding: '批量向量化',
  es_write: '写入 ES BM25',
  milvus_write: '写入 Milvus 向量库',
  done: '任务完成',
  failed: '任务失败',
};

export interface NormalizedBox {
  leftPct: number;
  topPct: number;
  widthPct: number;
  heightPct: number;
}

/**
 * Normalize a single ChunkPosition using its OWN pageSize (C1-C4 strict contract).
 * Clamps safely to [0, 100] so overlays never overflow the canvas container.
 */
export function normalizeBBox(position: ChunkPosition): NormalizedBox | null {
  const [left, right, top, bottom] = position.rect;
  const [pageW, pageH] = position.pageSize;
  if (!pageW || !pageH || pageW <= 0 || pageH <= 0) return null;
  const rawW = right - left;
  const rawH = bottom - top;
  if (rawW <= 0 || rawH <= 0) return null;

  const leftPct = Math.max(0, Math.min(100, (left / pageW) * 100));
  const topPct = Math.max(0, Math.min(100, (top / pageH) * 100));
  const widthPct = Math.max(0.4, Math.min(100 - leftPct, (rawW / pageW) * 100));
  const heightPct = Math.max(0.4, Math.min(100 - topPct, (rawH / pageH) * 100));

  return { leftPct, topPct, widthPct, heightPct };
}

export function uniqueSortedPages(positions: ChunkPosition[]): number[] {
  if (positions.length === 0) return [];
  const set = new Set<number>();
  for (const pos of positions) {
    if (Number.isInteger(pos.page) && pos.page >= 1) {
      set.add(pos.page);
    }
  }
  return Array.from(set).sort((a, b) => a - b);
}
