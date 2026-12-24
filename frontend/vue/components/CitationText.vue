<script setup lang="ts">
import { computed, ref } from 'vue';
import type { CitationItem, RetrieveDebugResult } from '@/shared/contracts';
import { uniqueSortedPages } from '@/lib/format';

type TermHit = RetrieveDebugResult['termHits'][number];

const props = withDefaults(
  defineProps<{
    text: string;
    citations?: CitationItem[];
    termHits?: TermHit[];
    activeCitationIndex?: number | null;
  }>(),
  {
    citations: undefined,
    termHits: undefined,
    activeCitationIndex: null,
  },
);

const emit = defineEmits<{
  (e: 'select-citation', citation: CitationItem): void;
}>();

const CITATION_TOKEN_RE = /(\[\d+\])/g;
const hoveredIdx = ref<number | null>(null);

const citationMap = computed(() => {
  const map = new Map<number, CitationItem>();
  if (props.citations) {
    for (const item of props.citations) {
      map.set(item.index, item);
    }
  }
  return map;
});

const uniqueTermHits = computed(() => {
  if (!props.termHits || props.termHits.length === 0) return [];
  return Array.from(
    new Map(
      props.termHits
        .filter((h) => h.surface.trim().length > 0)
        .map((h) => [h.surface, h]),
    ).values(),
  ).sort((a, b) => b.surface.length - a.surface.length);
});

interface TextPart {
  kind: 'plain' | 'term';
  text: string;
  hit?: TermHit;
}

type TokenNode =
  | { kind: 'text'; parts: TextPart[] }
  | { kind: 'raw-citation'; text: string }
  | { kind: 'citation'; citation: CitationItem; pages: number[] };

function splitGlossary(segment: string): TextPart[] {
  const hits = uniqueTermHits.value;
  if (hits.length === 0 || !segment) {
    return [{ kind: 'plain', text: segment }];
  }
  const escaped = hits.map((h) => h.surface.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'));
  const re = new RegExp(`(${escaped.join('|')})`, 'gi');
  const lookup = new Map(hits.map((h) => [h.surface.toLowerCase(), h]));

  return segment
    .split(re)
    .filter((p) => p.length > 0)
    .map((part) => {
      const hit = lookup.get(part.toLowerCase());
      return hit ? { kind: 'term' as const, text: part, hit } : { kind: 'plain' as const, text: part };
    });
}

const nodes = computed<TokenNode[]>(() => {
  return props.text.split(CITATION_TOKEN_RE).map((part) => {
    const match = /^\[(\d+)\]$/.exec(part);
    if (!match) {
      return { kind: 'text', parts: splitGlossary(part) };
    }
    const cit = citationMap.value.get(Number(match[1]));
    if (!cit) {
      return { kind: 'raw-citation', text: part };
    }
    return {
      kind: 'citation',
      citation: cit,
      pages: uniqueSortedPages(cit.positions),
    };
  });
});

function citationButtonClass(cit: CitationItem): string {
  const isActive = props.activeCitationIndex === cit.index;
  if (cit.verification === 'verified') {
    return isActive
      ? 'border-[var(--accent-primary)] bg-[var(--accent-primary)] text-white shadow-xs'
      : 'border-[var(--status-verified-border)] bg-[var(--status-verified-bg)] text-[var(--status-verified)] hover:border-[var(--accent-primary)] hover:bg-[var(--accent-primary-soft)] hover:text-[var(--accent-primary)]';
  }
  if (cit.verification === 'reference') {
    return isActive
      ? 'border-[var(--accent-primary)] bg-[var(--accent-primary)] text-white shadow-xs'
      : 'border-[var(--status-reference-border)] bg-[var(--status-reference-bg)] text-[var(--status-reference)] hover:border-[var(--accent-primary)] hover:bg-[var(--accent-primary-soft)] hover:text-[var(--accent-primary)]';
  }
  return isActive
    ? 'border-[var(--status-danger)] bg-[var(--status-danger)] text-white shadow-xs'
    : 'border-[var(--status-danger-border)] bg-[var(--status-danger-bg)] text-[var(--status-danger)] hover:border-[var(--status-danger)]';
}
</script>

<template>
  <div class="max-w-[76ch] whitespace-pre-wrap break-words text-[13.5px] leading-[1.75] text-[var(--ink-primary)]">
    <template v-for="(node, idx) in nodes" :key="`tok-${idx}`">
      <template v-if="node.kind === 'text'">
        <template v-for="(part, pIdx) in node.parts" :key="`seg-${idx}-${pIdx}`">
          <span
            v-if="part.kind === 'term' && part.hit"
            :title="`${part.hit.term}：${part.hit.definition}`"
            class="group relative cursor-help rounded-sm border-b border-dashed border-[var(--accent-primary)] bg-[var(--accent-primary-soft)]/50 px-0.5 text-[var(--ink-primary)] transition-colors hover:bg-[var(--accent-primary-soft)]"
          >
            {{ part.text }}
            <span class="pointer-events-none absolute bottom-full left-0 z-30 mb-2 hidden w-64 rounded-lg border border-[var(--ink-primary)]/15 bg-[var(--ink-primary)] p-2.5 text-[11.5px] font-normal leading-relaxed text-white shadow-[var(--shadow-popover)] group-hover:block">
              <strong class="mb-0.5 block text-[11px] font-semibold text-[var(--accent-primary-border)]">
                术语：{{ part.hit.term }}
              </strong>
              <span class="text-slate-200">{{ part.hit.definition }}</span>
            </span>
          </span>
          <template v-else>{{ part.text }}</template>
        </template>
      </template>

      <span
        v-else-if="node.kind === 'raw-citation'"
        class="font-mono-data mx-0.5 inline-flex rounded border border-[var(--rule-hairline)] bg-[var(--surface-recessed)] px-1 text-[11px] text-[var(--ink-tertiary)]"
      >
        {{ node.text }}
      </span>

      <span
        v-else
        class="relative mx-0.5 inline-block align-baseline"
        @mouseenter="hoveredIdx = idx"
        @mouseleave="hoveredIdx = hoveredIdx === idx ? null : hoveredIdx"
      >
        <button
          type="button"
          :aria-label="`查看引用 ${node.citation.index}：${node.citation.docName}`"
          :class="[
            'font-mono-data inline-flex cursor-pointer items-center rounded-md border px-1.5 py-0 text-[11px] font-semibold leading-[1.45] transition-all',
            citationButtonClass(node.citation),
          ]"
          @click="emit('select-citation', node.citation)"
          @focus="hoveredIdx = idx"
          @blur="hoveredIdx = hoveredIdx === idx ? null : hoveredIdx"
        >
          [{{ node.citation.index }}]
        </button>

        <span
          v-if="hoveredIdx === idx"
          class="pointer-events-none absolute bottom-full left-1/2 z-40 mb-2 w-72 -translate-x-1/2 rounded-xl border border-[var(--rule-hairline)] bg-[var(--surface-panel)] p-3 text-left shadow-[var(--shadow-popover)]"
        >
          <span class="flex items-center justify-between gap-2 text-[11.5px]">
            <span class="flex min-w-0 items-center gap-1.5">
              <strong class="truncate font-semibold text-[var(--ink-primary)]">
                {{ node.citation.docName }}
              </strong>
              <span
                v-if="node.citation.docVersion != null"
                class="font-mono-data shrink-0 rounded bg-[var(--surface-recessed)] px-1 py-0 text-[10px] leading-tight text-[var(--ink-secondary)]"
              >
                第 {{ node.citation.docVersion }} 版
              </span>
            </span>
            <span class="font-mono-data shrink-0 rounded-full bg-[var(--surface-recessed)] px-1.5 py-0.5 text-[10px] font-medium text-[var(--ink-secondary)]">
              匹配度 {{ (node.citation.supportScore * 100).toFixed(0) }}%
            </span>
          </span>
          <span class="font-mono-data mt-1 block text-[10.5px] text-[var(--ink-tertiary)]">
            {{
              node.citation.verification === 'verified'
                ? '已核验'
                : node.citation.verification === 'reference'
                  ? '参考佐证'
                  : '未通过强核验'
            }}
            ·
            {{ node.pages.length > 0 ? `第 ${node.pages.join('、')} 页` : '无 PDF 坐标' }}
          </span>
          <span class="mt-1.5 line-clamp-3 block rounded-md bg-[var(--surface-subtle)] p-2 text-[11px] leading-snug text-[var(--ink-secondary)]">
            {{ node.citation.snippet }}
          </span>
          <span class="mt-2 block text-[10.5px] font-medium text-[var(--accent-primary)]">
            点击在右侧定位原文高亮 →
          </span>
        </span>
      </span>
    </template>
  </div>
</template>
