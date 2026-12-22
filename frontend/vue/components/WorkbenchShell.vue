<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue';
import { RouterLink, RouterView, useRoute } from 'vue-router';
import { getHealth, listDocuments, type HealthResponse } from '@/lib/api-client';
import AppIcon, { type IconName } from './AppIcon.vue';
import ArchivalBadge from './ArchivalBadge.vue';

interface NavItem {
  to: string;
  label: string;
  matchPrefix: string;
  icon: IconName;
}

const NAV_ITEMS: NavItem[] = [
  { to: '/chat', label: '溯源问答', matchPrefix: '/chat', icon: 'chat' },
  { to: '/docs', label: '文档中台', matchPrefix: '/docs', icon: 'document' },
  { to: '/eval', label: '离线评测', matchPrefix: '/eval', icon: 'chart' },
];

const route = useRoute();
const health = ref<HealthResponse | null>(null);
const healthError = ref(false);
const defaultReviewDocId = ref<string | null>(null);
const showModels = ref(false);
const popoverRef = ref<HTMLDivElement | null>(null);

const pathname = computed(() => route.path);
const isReviewRoute = computed(
  () => pathname.value.startsWith('/docs/') && pathname.value.endsWith('/review'),
);
const storageLabel = computed(() =>
  health.value?.docStoreMode === 'es-only' ? 'ES Only' : 'ES + Milvus',
);

const serviceEntries = computed(() => {
  if (!health.value) return [];
  return [
    ['MySQL', health.value.services.mysql],
    ['Redis', health.value.services.redis],
    ['ES', health.value.services.elasticsearch],
    ['Milvus', health.value.services.milvus],
    ['MinIO', health.value.services.minio],
  ] as const;
});

function isNavActive(item: NavItem): boolean {
  return item.to === '/docs'
    ? pathname.value === '/docs'
    : pathname.value.startsWith(item.matchPrefix);
}

function navLinkClass(active: boolean): string {
  return `inline-flex items-center gap-1.5 rounded-full px-3 py-1.5 text-[13px] font-medium whitespace-nowrap transition-all ${
    active
      ? 'bg-[var(--surface-panel)] text-[var(--accent-primary)] shadow-[0_1px_3px_rgba(15,23,42,0.08)] ring-1 ring-[var(--rule-hairline)]'
      : 'text-[var(--ink-secondary)] hover:text-[var(--ink-primary)] hover:bg-[var(--surface-panel)]/60'
  }`;
}

let probeController: AbortController | null = null;

function refreshProbe() {
  probeController?.abort();
  const controller = new AbortController();
  probeController = controller;
  Promise.all([
    getHealth(controller.signal).catch(() => null),
    listDocuments(undefined, controller.signal).catch(() => null),
  ]).then(([healthData, docsData]) => {
    if (controller.signal.aborted) return;
    if (healthData) {
      health.value = healthData;
      healthError.value = false;
    } else {
      healthError.value = true;
    }
    if (docsData?.items?.length) {
      const preferred =
        docsData.items.find((d) => d.ext.toLowerCase() === 'pdf' && d.chunkCount > 0) ??
        docsData.items.find((d) => d.chunkCount > 0) ??
        docsData.items[0];
      defaultReviewDocId.value = preferred?.id ?? null;
    }
  });
}

watch(
  () => route.path,
  () => {
    refreshProbe();
  },
  { immediate: true },
);

function handlePointerDown(event: MouseEvent) {
  if (popoverRef.value && !popoverRef.value.contains(event.target as Node)) {
    showModels.value = false;
  }
}

function handleKeyDown(event: KeyboardEvent) {
  if (event.key === 'Escape') showModels.value = false;
}

watch(showModels, (open) => {
  if (open) {
    document.addEventListener('mousedown', handlePointerDown);
    document.addEventListener('keydown', handleKeyDown);
  } else {
    document.removeEventListener('mousedown', handlePointerDown);
    document.removeEventListener('keydown', handleKeyDown);
  }
});

onBeforeUnmount(() => {
  probeController?.abort();
  document.removeEventListener('mousedown', handlePointerDown);
  document.removeEventListener('keydown', handleKeyDown);
});
</script>

<template>
  <div class="flex min-h-screen flex-col bg-[var(--surface-canvas)] text-[var(--ink-primary)]">
    <header class="sticky top-0 z-30 border-b border-[var(--rule-hairline)] bg-[var(--surface-panel)]/95 backdrop-blur-sm">
      <div class="flex h-[52px] items-center justify-between gap-3 px-3 sm:px-4 lg:px-5">
        <!-- Left: Brand & Pill Nav -->
        <div class="flex min-w-0 items-center gap-3 lg:gap-5">
          <RouterLink
            to="/"
            class="group flex shrink-0 items-center gap-2.5 text-[var(--ink-primary)] transition-colors"
          >
            <span class="flex h-8 w-8 items-center justify-center rounded-lg bg-gradient-to-br from-[#4f46e5] to-[#6d28d9] text-white shadow-[0_2px_6px_rgba(79,70,229,0.28)] transition-transform group-hover:scale-[1.02]">
              <AppIcon name="archive" :size="16" />
            </span>
            <div class="hidden leading-tight sm:block">
              <span class="font-editorial block text-[14px] font-semibold tracking-tight text-[var(--ink-primary)]">
                档案情报工作台
              </span>
              <span class="font-mono-data block text-[10px] font-medium text-[var(--ink-tertiary)]">
                RAG Workbench
              </span>
            </div>
          </RouterLink>

          <nav
            aria-label="主导航"
            class="archival-scroll flex max-w-full items-center gap-0.5 overflow-x-auto rounded-full border border-[var(--rule-hairline)] bg-[var(--surface-recessed)]/85 p-1"
          >
            <RouterLink
              v-for="item in NAV_ITEMS"
              :key="item.to"
              :to="item.to"
              :aria-current="isNavActive(item) ? 'page' : undefined"
              :class="navLinkClass(isNavActive(item))"
            >
              <AppIcon
                :name="item.icon"
                :size="14"
                :class="isNavActive(item) ? 'text-[var(--accent-primary)]' : 'text-[var(--ink-tertiary)]'"
              />
              <span>{{ item.label }}</span>
            </RouterLink>

            <RouterLink
              :to="defaultReviewDocId ? `/docs/${encodeURIComponent(defaultReviewDocId)}/review` : '/docs'"
              :aria-current="isReviewRoute ? 'page' : undefined"
              :class="navLinkClass(isReviewRoute)"
            >
              <AppIcon
                name="review"
                :size="14"
                :class="isReviewRoute ? 'text-[var(--accent-primary)]' : 'text-[var(--ink-tertiary)]'"
              />
              <span>审核台</span>
            </RouterLink>
          </nav>
        </div>

        <!-- Right: Runtime Status & Model Popover -->
        <div ref="popoverRef" class="relative flex shrink-0 items-center gap-2">
          <template v-if="health">
            <div class="hidden items-center gap-2 rounded-full border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-2.5 py-1 text-[11.5px] text-[var(--ink-secondary)] md:inline-flex">
              <span
                :class="[
                  'h-2 w-2 rounded-full',
                  health.status === 'ready'
                    ? 'bg-[var(--status-verified)] shadow-[0_0_0_2px_var(--status-verified-bg)]'
                    : 'bg-[var(--status-warn)] shadow-[0_0_0_2px_var(--status-warn-bg)]',
                ]"
              />
              <span class="font-mono-data font-medium text-[var(--ink-primary)]">
                {{ health.mode }}
              </span>
              <span class="h-3 w-px bg-[var(--rule-hairline)]" />
              <span class="font-mono-data text-[var(--ink-secondary)]">{{ storageLabel }}</span>
              <span class="hidden h-3 w-px bg-[var(--rule-hairline)] lg:inline-block" />
              <span class="hidden items-center gap-1 lg:inline-flex">
                <span class="text-[var(--ink-tertiary)]">已索引</span>
                <strong class="font-mono-data font-semibold text-[var(--ink-primary)]">
                  {{ health.indexedChunks }}
                </strong>
              </span>
            </div>

            <button
              type="button"
              :aria-expanded="showModels"
              aria-haspopup="dialog"
              :class="[
                'inline-flex items-center gap-1.5 rounded-full border px-2.5 py-1 text-[11.5px] transition-colors',
                showModels
                  ? 'border-[var(--accent-primary-border)] bg-[var(--accent-primary-soft)] text-[var(--accent-primary)]'
                  : 'border-[var(--rule-hairline)] bg-[var(--surface-panel)] text-[var(--ink-secondary)] hover:border-[var(--rule-strong)] hover:text-[var(--ink-primary)]',
              ]"
              @click="showModels = !showModels"
            >
              <AppIcon name="cpu" :size="13" class="shrink-0" />
              <span class="font-mono-data hidden max-w-[140px] truncate xl:inline">
                {{ health.models.balanced }}
              </span>
              <span class="font-medium xl:hidden">运行态</span>
              <AppIcon
                name="chevron-down"
                :size="12"
                :class="['transition-transform', showModels ? 'rotate-180' : '']"
              />
            </button>

            <div
              v-if="showModels"
              role="dialog"
              aria-label="运行时模型与存储状态"
              class="absolute right-0 top-11 z-50 w-80 rounded-xl border border-[var(--rule-hairline)] bg-[var(--surface-panel)] p-4 shadow-[var(--shadow-popover)]"
            >
              <div class="mb-3 flex items-center justify-between border-b border-[var(--rule-hairline)] pb-2.5">
                <div>
                  <span class="block text-[12.5px] font-semibold text-[var(--ink-primary)]">
                    运行时模型与存储状态
                  </span>
                  <span class="font-mono-data text-[10.5px] text-[var(--ink-tertiary)]">
                    {{ health.mode }} · {{ storageLabel }} · {{ health.indexedChunks }} 块
                  </span>
                </div>
                <ArchivalBadge :tone="health.status === 'ready' ? 'success' : 'warn'" mono>
                  {{ health.status }}
                </ArchivalBadge>
              </div>
              <dl class="space-y-1.5 text-[12px]">
                <div class="flex justify-between gap-2">
                  <dt class="text-[var(--ink-tertiary)]">快速模型</dt>
                  <dd class="font-mono-data truncate text-[var(--ink-primary)]">{{ health.models.fast }}</dd>
                </div>
                <div class="flex justify-between gap-2">
                  <dt class="text-[var(--ink-tertiary)]">主力模型</dt>
                  <dd class="font-mono-data truncate text-[var(--ink-primary)]">{{ health.models.balanced }}</dd>
                </div>
                <div class="flex justify-between gap-2">
                  <dt class="text-[var(--ink-tertiary)]">高阶模型</dt>
                  <dd class="font-mono-data truncate text-[var(--ink-primary)]">{{ health.models.premium }}</dd>
                </div>
                <div class="flex justify-between gap-2">
                  <dt class="text-[var(--ink-tertiary)]">向量模型</dt>
                  <dd class="font-mono-data truncate text-[var(--ink-primary)]">{{ health.models.embed }}</dd>
                </div>
                <div class="flex justify-between gap-2">
                  <dt class="text-[var(--ink-tertiary)]">重排模型</dt>
                  <dd class="font-mono-data truncate text-[var(--ink-primary)]">{{ health.models.rerank }}</dd>
                </div>
                <div class="flex justify-between gap-2">
                  <dt class="text-[var(--ink-tertiary)]">VLM / OCR</dt>
                  <dd class="font-mono-data truncate text-[var(--ink-primary)]">{{ health.models.vlmOcr }}</dd>
                </div>
              </dl>
              <div class="mt-3 flex flex-wrap gap-1.5 border-t border-[var(--rule-hairline)] pt-2.5">
                <ArchivalBadge
                  v-for="[name, ok] in serviceEntries"
                  :key="name"
                  :tone="ok ? 'success' : 'danger'"
                  mono
                >
                  {{ name }} {{ ok ? 'OK' : 'OFF' }}
                </ArchivalBadge>
              </div>
            </div>
          </template>
          <ArchivalBadge v-else-if="healthError" tone="danger" mono>
            探针离线
          </ArchivalBadge>
          <span v-else class="font-mono-data text-[11px] text-[var(--ink-tertiary)]">
            探针连接中…
          </span>
        </div>
      </div>
    </header>

    <main class="flex min-h-0 flex-1 flex-col">
      <slot>
        <RouterView />
      </slot>
    </main>
  </div>
</template>
