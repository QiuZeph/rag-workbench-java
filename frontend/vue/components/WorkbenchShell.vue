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

const PRIMARY_NAV: NavItem[] = [
  { to: '/chat', label: '知识问答', matchPrefix: '/chat', icon: 'chat' },
  { to: '/docs', label: '文档管理', matchPrefix: '/docs', icon: 'document' },
];

const route = useRoute();
const health = ref<HealthResponse | null>(null);
const healthError = ref(false);
const defaultReviewDocId = ref<string | null>(null);
const showTools = ref(false);
const showModels = ref(false);
const toolsRef = ref<HTMLDivElement | null>(null);
const popoverRef = ref<HTMLDivElement | null>(null);

const pathname = computed(() => route.path);
const isReviewRoute = computed(
  () => pathname.value.startsWith('/docs/') && pathname.value.endsWith('/review'),
);
const isEvalRoute = computed(() => pathname.value.startsWith('/eval'));
const isToolsActive = computed(() => isReviewRoute.value || isEvalRoute.value);
const reviewTarget = computed(() =>
  defaultReviewDocId.value ? `/docs/${encodeURIComponent(defaultReviewDocId.value)}/review` : '/docs',
);
const storageLabel = computed(() =>
  health.value?.docStoreMode === 'es-only' ? 'ES Only' : 'ES + Milvus',
);
const statusShortLabel = computed(() => {
  if (!health.value) return '';
  if (health.value.status !== 'ready') return '服务降级';
  return health.value.mode === 'mock' ? '在线演示' : '运行正常';
});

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
      : 'text-[var(--ink-secondary)] hover:text-[var(--ink-primary)] hover:bg-[var(--surface-panel)]/70'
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
    showTools.value = false;
    showModels.value = false;
    refreshProbe();
  },
  { immediate: true },
);

function handlePointerDown(event: MouseEvent) {
  const target = event.target as Node;
  if (showTools.value && toolsRef.value && !toolsRef.value.contains(target)) {
    showTools.value = false;
  }
  if (showModels.value && popoverRef.value && !popoverRef.value.contains(target)) {
    showModels.value = false;
  }
}

function handleKeyDown(event: KeyboardEvent) {
  if (event.key === 'Escape') {
    showTools.value = false;
    showModels.value = false;
  }
}

watch(
  () => showTools.value || showModels.value,
  (open) => {
    if (open) {
      document.addEventListener('mousedown', handlePointerDown);
      document.addEventListener('keydown', handleKeyDown);
    } else {
      document.removeEventListener('mousedown', handlePointerDown);
      document.removeEventListener('keydown', handleKeyDown);
    }
  },
);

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
        <!-- Left: Clean Brand & Calm Navigation -->
        <div class="flex min-w-0 items-center gap-3 lg:gap-4">
          <RouterLink
            to="/chat"
            class="group flex shrink-0 items-center gap-2.5 text-[var(--ink-primary)] transition-colors"
          >
            <span class="flex h-8 w-8 items-center justify-center rounded-lg bg-[var(--accent-primary)] text-white transition-transform group-hover:scale-[1.02]">
              <AppIcon name="archive" :size="16" />
            </span>
            <div class="hidden leading-tight sm:block">
              <span class="font-editorial block text-[14px] font-semibold tracking-tight text-[var(--ink-primary)]">
                企业知识问答
              </span>
              <span class="block text-[10.5px] font-medium text-[var(--ink-tertiary)]">
                智能知识库
              </span>
            </div>
          </RouterLink>

          <nav
            aria-label="主导航"
            class="flex items-center gap-0.5 rounded-full border border-[var(--rule-hairline)] bg-[var(--surface-recessed)]/80 p-1"
          >
            <RouterLink
              v-for="item in PRIMARY_NAV"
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

            <!-- Engineering tools dropdown (keeps Review, Eval, Overview 1 click away without clutter) -->
            <div ref="toolsRef" class="relative">
              <button
                type="button"
                :aria-expanded="showTools"
                aria-haspopup="menu"
                :class="navLinkClass(isToolsActive || showTools)"
                @click="showTools = !showTools"
              >
                <AppIcon
                  name="review"
                  :size="14"
                  :class="isToolsActive || showTools ? 'text-[var(--accent-primary)]' : 'text-[var(--ink-tertiary)]'"
                />
                <span>{{ isReviewRoute ? '审核台' : isEvalRoute ? '离线评测' : '工程工具' }}</span>
                <AppIcon
                  name="chevron-down"
                  :size="12"
                  :class="['transition-transform', showTools ? 'rotate-180' : '']"
                />
              </button>

              <div
                v-if="showTools"
                role="menu"
                aria-label="工程工具菜单"
                class="absolute left-0 top-10 z-50 w-60 rounded-xl border border-[var(--rule-hairline)] bg-[var(--surface-panel)] p-1.5 shadow-[var(--shadow-popover)]"
              >
                <RouterLink
                  :to="reviewTarget"
                  role="menuitem"
                  :class="[
                    'flex items-start gap-2.5 rounded-lg px-2.5 py-2 transition-colors',
                    isReviewRoute
                      ? 'bg-[var(--accent-primary-soft)] text-[var(--accent-primary)]'
                      : 'text-[var(--ink-primary)] hover:bg-[var(--surface-hover)]',
                  ]"
                  @click="showTools = false"
                >
                  <AppIcon name="review" :size="15" class="mt-0.5 shrink-0" />
                  <span class="min-w-0">
                    <span class="block text-[12.5px] font-medium">切片审核台</span>
                    <span class="block text-[11px] text-[var(--ink-tertiary)]">
                      PDF 坐标对照与分块人工修订
                    </span>
                  </span>
                </RouterLink>

                <RouterLink
                  to="/eval"
                  role="menuitem"
                  :class="[
                    'flex items-start gap-2.5 rounded-lg px-2.5 py-2 transition-colors',
                    isEvalRoute
                      ? 'bg-[var(--accent-primary-soft)] text-[var(--accent-primary)]'
                      : 'text-[var(--ink-primary)] hover:bg-[var(--surface-hover)]',
                  ]"
                  @click="showTools = false"
                >
                  <AppIcon name="chart" :size="15" class="mt-0.5 shrink-0" />
                  <span class="min-w-0">
                    <span class="block text-[12.5px] font-medium">离线评测看板</span>
                    <span class="block text-[11px] text-[var(--ink-tertiary)]">
                      B0–B5 消融指标与逐题 Diff
                    </span>
                  </span>
                </RouterLink>

                <div class="my-1 border-t border-[var(--rule-hairline)]" />

                <RouterLink
                  to="/overview"
                  role="menuitem"
                  class="flex items-start gap-2.5 rounded-lg px-2.5 py-2 text-[var(--ink-secondary)] transition-colors hover:bg-[var(--surface-hover)] hover:text-[var(--ink-primary)]"
                  @click="showTools = false"
                >
                  <AppIcon name="archive" :size="15" class="mt-0.5 shrink-0" />
                  <span class="min-w-0">
                    <span class="block text-[12.5px] font-medium">系统能力总览</span>
                    <span class="block text-[11px] text-[var(--ink-tertiary)]">
                      查看架构模块与完整入口
                    </span>
                  </span>
                </RouterLink>
              </div>
            </div>
          </nav>
        </div>

        <!-- Right: Single Quiet Runtime Status Pill (expands to full diagnostics on click) -->
        <div ref="popoverRef" class="relative flex shrink-0 items-center">
          <template v-if="health">
            <button
              type="button"
              :aria-expanded="showModels"
              aria-haspopup="dialog"
              :class="[
                'inline-flex items-center gap-2 rounded-full border px-3 py-1.5 text-[12px] transition-colors',
                showModels
                  ? 'border-[var(--accent-primary-border)] bg-[var(--accent-primary-soft)] text-[var(--accent-primary)]'
                  : 'border-[var(--rule-hairline)] bg-[var(--surface-panel)] text-[var(--ink-secondary)] hover:border-[var(--rule-strong)] hover:text-[var(--ink-primary)]',
              ]"
              @click="showModels = !showModels"
            >
              <span
                :class="[
                  'h-2 w-2 shrink-0 rounded-full',
                  health.status === 'ready'
                    ? 'bg-[var(--status-verified)] shadow-[0_0_0_2px_var(--status-verified-bg)]'
                    : 'bg-[var(--status-warn)] shadow-[0_0_0_2px_var(--status-warn-bg)]',
                ]"
              />
              <span class="font-medium text-[var(--ink-primary)]">{{ statusShortLabel }}</span>
              <span class="hidden text-[11px] text-[var(--ink-tertiary)] sm:inline">
                · {{ health.indexedChunks }} 段
              </span>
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
                    {{ health.mode }} · {{ storageLabel }} · {{ health.indexedChunks }} 段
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
            服务未连接
          </ArchivalBadge>
          <span v-else class="font-mono-data text-[11px] text-[var(--ink-tertiary)]">
            连接中…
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
