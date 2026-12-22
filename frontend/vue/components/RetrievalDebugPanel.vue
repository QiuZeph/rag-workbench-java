<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import type { RetrievalFilters, RetrieveDebugResult, RetrieveHit } from '@/shared/contracts';
import { debugRetrieve } from '@/lib/api-client';
import {
  CHUNK_KIND_LABEL,
  DEPARTMENT_SHORT_LABEL,
  formatLatencyMs,
  ROLE_SHORT_LABEL,
  uniqueSortedPages,
} from '@/lib/format';
import AppIcon from './AppIcon.vue';
import ArchivalBadge from './ArchivalBadge.vue';

const props = withDefaults(
  defineProps<{
    initialQuery?: string;
    selectedDocIds: string[];
    accessRole?: string;
    department?: string;
    headingPath?: string[];
    bypassCache?: boolean;
  }>(),
  {
    initialQuery: '',
    accessRole: undefined,
    department: undefined,
    headingPath: undefined,
    bypassCache: false,
  },
);

const emit = defineEmits<{
  (e: 'inspect-hit', hit: RetrieveHit): void;
}>();

type StageKey = 'bm25Top' | 'vectorTop' | 'hydeTop' | 'rrfTop' | 'finalTop';

interface StageColumn {
  key: StageKey;
  title: string;
  scoreKey: keyof RetrieveHit['scores'];
  badge?: string;
}

const BASE_STAGE_COLUMNS: StageColumn[] = [
  { key: 'bm25Top', title: 'ES BM25', scoreKey: 'bm25' },
  { key: 'vectorTop', title: '原向量（Vector）', scoreKey: 'vector' },
  { key: 'hydeTop', title: 'HyDE 向量', scoreKey: 'vector', badge: '第 3 路' },
  { key: 'rrfTop', title: 'RRF 融合', scoreKey: 'rrf' },
  { key: 'finalTop', title: 'Final 精排', scoreKey: 'final' },
];

const query = ref(props.initialQuery);
const topK = ref(6);
const enableGlossary = ref(true);
const enableHyde = ref(true);
const enableRerank = ref(true);
const enableParentExpand = ref(true);
const viewMode = ref<'grid' | StageKey>('grid');

const result = ref<RetrieveDebugResult | null>(null);
const loading = ref(false);
const errorMsg = ref<string | null>(null);

watch(
  () => props.initialQuery,
  (next) => {
    if (next && !query.value) {
      query.value = next;
    }
  },
);

function getStageHits(res: RetrieveDebugResult, key: StageKey): RetrieveHit[] {
  if (key === 'hydeTop') return res.hydeTop ?? [];
  return res[key];
}

function hasActiveFilters(filters?: RetrievalFilters): boolean {
  if (!filters) return false;
  return Boolean(
    filters.accessRole ||
      filters.department ||
      (filters.headingPath && filters.headingPath.length > 0),
  );
}

const showHydeColumn = computed(() => {
  if (!result.value) return false;
  return Boolean(
    (result.value.hydeTop && result.value.hydeTop.length > 0) ||
      result.value.hydeDoc ||
      result.value.route.needsHyde,
  );
});

const activeColumns = computed(() =>
  showHydeColumn.value
    ? BASE_STAGE_COLUMNS
    : BASE_STAGE_COLUMNS.filter((col) => col.key !== 'hydeTop'),
);

const effectiveViewMode = computed<'grid' | StageKey>(() =>
  viewMode.value === 'hydeTop' && !showHydeColumn.value ? 'grid' : viewMode.value,
);

const visibleColumns = computed(() =>
  effectiveViewMode.value === 'grid'
    ? activeColumns.value
    : activeColumns.value.filter((c) => c.key === effectiveViewMode.value),
);

const normalizedHeadingList = computed(() =>
  (props.headingPath ?? []).map((h) => h.trim()).filter(Boolean),
);

async function handleRun() {
  const q = query.value.trim();
  if (!q) return;
  loading.value = true;
  errorMsg.value = null;
  try {
    const normalizedDept =
      props.department && props.department !== 'all' ? props.department : undefined;
    const normalizedHeading = normalizedHeadingList.value;
    const data = await debugRetrieve({
      query: q,
      docIds: props.selectedDocIds.length > 0 ? props.selectedDocIds : undefined,
      topK: topK.value,
      enableGlossary: enableGlossary.value,
      enableHyde: enableHyde.value,
      enableRerank: enableRerank.value,
      enableParentExpand: enableParentExpand.value,
      accessRole: props.accessRole || undefined,
      department: normalizedDept,
      headingPath: normalizedHeading.length > 0 ? normalizedHeading : undefined,
      bypassCache: props.bypassCache,
    });
    result.value = data;
  } catch (err) {
    errorMsg.value = err instanceof Error ? err.message : '检索调试请求失败';
  } finally {
    loading.value = false;
  }
}
</script>

<template>
  <div class="archival-scroll flex h-full min-h-0 flex-col overflow-y-auto bg-[var(--surface-canvas)] p-3.5 text-[12px]">
    <!-- Control form -->
    <form
      class="rounded-xl border border-[var(--rule-hairline)] bg-[var(--surface-panel)] p-3 shadow-[var(--shadow-card)]"
      @submit.prevent="handleRun"
    >
      <div class="flex gap-2">
        <div class="relative flex-1">
          <AppIcon
            name="search"
            :size="13"
            class="pointer-events-none absolute left-2.5 top-1/2 -translate-y-1/2 text-[var(--ink-tertiary)]"
          />
          <input
            v-model="query"
            type="text"
            placeholder="输入查询词，对比三路并行召回与精排得分…"
            class="w-full rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] py-1.5 pl-8 pr-2.5 text-[12px] text-[var(--ink-primary)] placeholder:text-[var(--ink-tertiary)] focus:border-[var(--accent-primary)] focus:bg-[var(--surface-panel)] focus:outline-none"
          />
        </div>
        <select
          v-model.number="topK"
          aria-label="TopK 数量"
          class="font-mono-data rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-2 text-[11px] text-[var(--ink-primary)]"
        >
          <option :value="4">Top 4</option>
          <option :value="6">Top 6</option>
          <option :value="10">Top 10</option>
        </select>
        <button
          type="submit"
          :disabled="loading || !query.trim()"
          class="rounded-lg bg-[var(--accent-primary)] px-3 py-1.5 text-[12px] font-medium text-white shadow-xs transition-colors hover:bg-[var(--accent-primary-hover)] disabled:opacity-45"
        >
          {{ loading ? '执行中…' : '调试检索' }}
        </button>
      </div>

      <!-- 4 toggle switches -->
      <div class="mt-2.5 flex flex-wrap items-center gap-x-4 gap-y-1.5 border-t border-[var(--rule-hairline)] pt-2.5 text-[11px] text-[var(--ink-secondary)]">
        <label class="flex cursor-pointer items-center gap-1.5">
          <input v-model="enableGlossary" type="checkbox" class="accent-[var(--accent-primary)]" />
          术语扩展（Glossary）
        </label>
        <label class="flex cursor-pointer items-center gap-1.5">
          <input v-model="enableHyde" type="checkbox" class="accent-[var(--accent-primary)]" />
          三路 HyDE
        </label>
        <label class="flex cursor-pointer items-center gap-1.5">
          <input v-model="enableRerank" type="checkbox" class="accent-[var(--accent-primary)]" />
          交叉重排（Rerank）
        </label>
        <label class="flex cursor-pointer items-center gap-1.5">
          <input
            v-model="enableParentExpand"
            type="checkbox"
            class="accent-[var(--accent-primary)]"
          />
          父块回填（Parent）
        </label>
      </div>

      <!-- Synced filter context strip -->
      <div class="mt-2 flex flex-wrap items-center gap-1.5 border-t border-[var(--rule-hairline)] pt-2 text-[10.5px]">
        <span class="inline-flex items-center gap-1 text-[var(--ink-tertiary)]">
          <AppIcon name="shield" :size="11" />
          随请求下传：
        </span>
        <ArchivalBadge :tone="accessRole && accessRole !== 'admin' ? 'accent' : 'neutral'" mono>
          角色:{{ accessRole ?? 'admin' }}
        </ArchivalBadge>
        <ArchivalBadge v-if="department && department !== 'all'" tone="info" mono>
          部门:{{ DEPARTMENT_SHORT_LABEL[department] ?? department }}({{ department }})
        </ArchivalBadge>
        <ArchivalBadge v-else tone="neutral" mono>部门:all</ArchivalBadge>
        <ArchivalBadge v-if="normalizedHeadingList.length > 0" tone="accent" mono>
          章节:{{ normalizedHeadingList.join(' / ') }}
        </ArchivalBadge>
        <ArchivalBadge v-if="bypassCache" tone="warn" mono>跳过缓存</ArchivalBadge>
      </div>
    </form>

    <div
      v-if="errorMsg"
      class="mt-3 flex items-center gap-1.5 rounded-lg border border-[var(--status-danger-border)] bg-[var(--status-danger-bg)] px-3 py-2 text-[12px] text-[var(--status-danger)]"
    >
      <AppIcon name="alert" :size="14" />
      <span>{{ errorMsg }}</span>
    </div>

    <div v-if="result" class="mt-3 space-y-3">
      <!-- Route + Cache + Applied Filters + Rewritten Query + Timings -->
      <div class="rounded-xl border border-[var(--rule-hairline)] bg-[var(--surface-panel)] p-3 shadow-[var(--shadow-card)]">
        <div class="flex flex-wrap items-center gap-1.5">
          <ArchivalBadge tone="info" mono>{{ result.route.intent }}</ArchivalBadge>
          <ArchivalBadge tone="neutral" mono>{{ result.route.complexity }}</ArchivalBadge>
          <ArchivalBadge v-if="result.cacheHit" tone="success" mono>
            <AppIcon name="zap" :size="11" />
            缓存命中
          </ArchivalBadge>
          <ArchivalBadge
            v-if="result.route.needsHyde || (result.hydeTop?.length ?? 0) > 0"
            tone="accent"
            mono
          >
            HyDE 三路{{ result.hydeTop ? ` (${result.hydeTop.length})` : '' }}
          </ArchivalBadge>
          <ArchivalBadge v-if="result.hydeRollback" tone="warn" mono>HyDE 回退</ArchivalBadge>
          <ArchivalBadge v-if="result.relaxPass" tone="warn" mono>宽松二次召回</ArchivalBadge>
          <span class="font-mono-data ml-auto text-[11px] font-semibold text-[var(--ink-primary)]">
            总耗时 {{ formatLatencyMs(result.timingsMs.total) }}
          </span>
        </div>

        <div
          v-if="hasActiveFilters(result.appliedFilters)"
          class="mt-2 flex flex-wrap items-center gap-1.5 text-[11px]"
        >
          <span class="text-[var(--ink-tertiary)]">生效前置过滤：</span>
          <ArchivalBadge v-if="result.appliedFilters?.accessRole" tone="accent" mono>
            角色:{{
              ROLE_SHORT_LABEL[result.appliedFilters.accessRole] ??
              result.appliedFilters.accessRole
            }}({{ result.appliedFilters.accessRole }})
          </ArchivalBadge>
          <ArchivalBadge v-if="result.appliedFilters?.department" tone="info" mono>
            部门:{{
              DEPARTMENT_SHORT_LABEL[result.appliedFilters.department] ??
              result.appliedFilters.department
            }}({{ result.appliedFilters.department }})
          </ArchivalBadge>
          <ArchivalBadge v-if="result.appliedFilters?.headingPath?.length" tone="neutral" mono>
            章节:{{ result.appliedFilters.headingPath.join(' / ') }}
          </ArchivalBadge>
        </div>

        <p class="mt-2 text-[11px] text-[var(--ink-secondary)]">
          路由依据：{{ result.route.reason }}
        </p>

        <p v-if="result.rewrittenQuery !== result.originalQuery" class="mt-1 text-[11px] text-[var(--ink-primary)]">
          <span class="text-[var(--ink-tertiary)]">改写查询：</span>
          {{ result.rewrittenQuery }}
        </p>

        <div v-if="result.termHits.length > 0" class="mt-2 flex flex-wrap items-center gap-1.5">
          <span class="text-[11px] text-[var(--ink-tertiary)]">命中术语：</span>
          <ArchivalBadge
            v-for="(th, i) in result.termHits"
            :key="`${th.term}-${i}`"
            tone="accent"
            class="cursor-help"
            :title="`${th.term}：${th.definition}`"
          >
            {{ th.surface }}→{{ th.term }}
          </ArchivalBadge>
        </div>

        <details
          v-if="result.hydeDoc"
          class="mt-2 rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] p-2"
        >
          <summary class="cursor-pointer text-[11px] font-medium text-[var(--ink-secondary)]">
            查看 HyDE 假设文档
          </summary>
          <p class="mt-1.5 whitespace-pre-wrap text-[11px] leading-relaxed text-[var(--ink-primary)]">
            {{ result.hydeDoc }}
          </p>
        </details>

        <!-- Timing breakdown strip -->
        <div class="mt-2.5 flex flex-wrap gap-x-3 gap-y-1 border-t border-[var(--rule-hairline)] pt-2 font-mono-data text-[10px] text-[var(--ink-secondary)]">
          <span>route {{ formatLatencyMs(result.timingsMs.route) }}</span>
          <span>glossary {{ formatLatencyMs(result.timingsMs.glossary) }}</span>
          <span>hyde {{ formatLatencyMs(result.timingsMs.hyde) }}</span>
          <span>bm25 {{ formatLatencyMs(result.timingsMs.bm25) }}</span>
          <span>vector {{ formatLatencyMs(result.timingsMs.vector) }}</span>
          <span>rrf {{ formatLatencyMs(result.timingsMs.rrf) }}</span>
          <span>rerank {{ formatLatencyMs(result.timingsMs.rerank) }}</span>
        </div>
      </div>

      <!-- Stage view switcher -->
      <div class="flex flex-wrap items-center gap-1.5">
        <button
          type="button"
          :class="[
            'rounded-full border px-2.5 py-1 text-[11px] font-medium transition-colors',
            effectiveViewMode === 'grid'
              ? 'border-[var(--accent-primary)] bg-[var(--accent-primary)] text-white'
              : 'border-[var(--rule-hairline)] bg-[var(--surface-panel)] text-[var(--ink-secondary)] hover:border-[var(--rule-strong)]',
          ]"
          @click="viewMode = 'grid'"
        >
          {{ showHydeColumn ? '五阶段并排' : '四阶段并排' }}
        </button>
        <button
          v-for="col in activeColumns"
          :key="col.key"
          type="button"
          :class="[
            'rounded-full border px-2.5 py-1 text-[11px] font-medium transition-colors',
            effectiveViewMode === col.key
              ? 'border-[var(--accent-primary)] bg-[var(--accent-primary)] text-white'
              : 'border-[var(--rule-hairline)] bg-[var(--surface-panel)] text-[var(--ink-secondary)] hover:border-[var(--rule-strong)]',
          ]"
          @click="viewMode = col.key"
        >
          {{ col.title }} ({{ getStageHits(result, col.key).length }})
        </button>
      </div>

      <!-- Multi-stage comparison columns -->
      <div :class="['grid gap-2.5', effectiveViewMode === 'grid' ? 'grid-cols-1 xl:grid-cols-2' : 'grid-cols-1']">
        <div
          v-for="col in visibleColumns"
          :key="col.key"
          :class="[
            'flex flex-col overflow-hidden rounded-xl border bg-[var(--surface-panel)] shadow-[var(--shadow-card)]',
            col.key === 'hydeTop'
              ? 'border-[var(--accent-primary-border)]'
              : 'border-[var(--rule-hairline)]',
          ]"
        >
          <div class="flex items-center justify-between border-b border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-3 py-2">
            <span class="flex items-center gap-1.5 text-[11.5px] font-semibold text-[var(--ink-primary)]">
              {{ col.title }}
              <ArchivalBadge v-if="col.badge" tone="accent" mono>{{ col.badge }}</ArchivalBadge>
            </span>
            <span class="font-mono-data text-[10.5px] text-[var(--ink-tertiary)]">
              {{ getStageHits(result, col.key).length }} 条
            </span>
          </div>

          <p v-if="getStageHits(result, col.key).length === 0" class="p-3.5 text-[11px] text-[var(--ink-tertiary)]">
            {{
              col.key === 'hydeTop' && result.hydeRollback
                ? '已触发 HyDE 熔断回退，保留原两路检索结果'
                : '无命中结果'
            }}
          </p>

          <div v-else class="divide-y divide-[var(--rule-hairline)]">
            <div
              v-for="(hit, idx) in getStageHits(result, col.key)"
              :key="`${col.key}-${hit.chunkId}-${idx}`"
              class="p-2.5 transition-colors hover:bg-[var(--surface-hover)]/75"
            >
              <div class="flex items-center justify-between gap-2">
                <div class="flex min-w-0 items-center gap-1.5">
                  <span class="font-mono-data shrink-0 text-[10px] font-semibold text-[var(--ink-tertiary)]">
                    #{{ idx + 1 }}
                  </span>
                  <span class="truncate text-[11.5px] font-medium text-[var(--ink-primary)]">
                    {{ hit.docName }}
                  </span>
                  <span
                    v-if="hit.docVersion != null"
                    class="font-mono-data shrink-0 rounded bg-[var(--surface-recessed)] px-1 py-0 text-[10px] leading-tight text-[var(--ink-secondary)]"
                  >
                    v{{ hit.docVersion }}
                  </span>
                  <ArchivalBadge tone="neutral" class="shrink-0">
                    {{ CHUNK_KIND_LABEL[hit.kind] }}
                  </ArchivalBadge>
                </div>
                <span class="font-mono-data shrink-0 rounded-md bg-[var(--accent-primary-soft)] px-1.5 py-0.5 text-[10px] font-semibold text-[var(--accent-primary)]">
                  {{ (hit.scores[col.scoreKey] ?? hit.scores.final).toFixed(4) }}
                </span>
              </div>

              <p
                v-if="hit.headingPath.length > 0"
                class="font-mono-data mt-1 truncate text-[10px] text-[var(--ink-tertiary)]"
              >
                § {{ hit.headingPath.join(' / ') }}
              </p>

              <p class="mt-1 line-clamp-3 text-[11px] leading-snug text-[var(--ink-secondary)]">
                {{ hit.snippet }}
              </p>

              <div class="mt-1.5 flex flex-wrap items-center justify-between gap-2">
                <span class="font-mono-data text-[10px] text-[var(--ink-tertiary)]">
                  {{
                    uniqueSortedPages(hit.positions).length > 0
                      ? `P${uniqueSortedPages(hit.positions).join(',P')}`
                      : '无坐标'
                  }}{{ hit.parentContent ? ' · 已回填父块' : '' }}
                </span>
                <button
                  type="button"
                  class="inline-flex items-center gap-1 rounded-md px-1.5 py-0.5 text-[10.5px] font-medium text-[var(--accent-primary)] transition-colors hover:bg-[var(--accent-primary-soft)]"
                  @click="emit('inspect-hit', hit)"
                >
                  <AppIcon name="target" :size="11" />
                  定位原文
                </button>
              </div>
            </div>
          </div>
        </div>
      </div>
    </div>

    <div
      v-else
      class="mt-6 rounded-xl border border-dashed border-[var(--rule-strong)] bg-[var(--surface-panel)] p-6 text-center"
    >
      <span class="mx-auto mb-2.5 flex h-9 w-9 items-center justify-center rounded-xl bg-[var(--accent-primary-soft)] text-[var(--accent-primary)]">
        <AppIcon name="search" :size="16" />
      </span>
      <p class="font-editorial text-[14px] font-semibold text-[var(--ink-primary)]">
        三路并行召回与精排透明对照
      </p>
      <p class="mt-1 text-[12px] leading-relaxed text-[var(--ink-secondary)]">
        输入查询并结合顶部角色/部门/章节过滤条件，对照 ES BM25、原向量、HyDE 向量、RRF 融合与 Final 精排变化。
      </p>
    </div>
  </div>
</template>
