<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue';
import { RouterLink } from 'vue-router';
import { getHealth, listDocuments, type HealthResponse } from '@/lib/api-client';
import AppIcon, { type IconName } from '@vue-app/components/AppIcon.vue';
import ArchivalBadge from '@vue-app/components/ArchivalBadge.vue';

interface WorkspaceCard {
  to: string;
  routeLabel: string;
  title: string;
  summary: string;
  capability: string;
  icon: IconName;
  primary: boolean;
}

const health = ref<HealthResponse | null>(null);
const healthOffline = ref(false);
const reviewDocId = ref<string | null>(null);
let controller: AbortController | null = null;

onMounted(() => {
  controller = new AbortController();
  const signal = controller.signal;
  Promise.all([
    getHealth(signal).catch(() => null),
    listDocuments(undefined, signal).catch(() => null),
  ]).then(([healthData, docsData]) => {
    if (signal.aborted) return;
    if (healthData) {
      health.value = healthData;
      healthOffline.value = false;
    } else {
      healthOffline.value = true;
    }
    if (docsData?.items?.length) {
      const preferred =
        docsData.items.find((d) => d.ext.toLowerCase() === 'pdf' && d.chunkCount > 0) ??
        docsData.items.find((d) => d.chunkCount > 0) ??
        docsData.items[0];
      reviewDocId.value = preferred?.id ?? null;
    }
  });
});

onBeforeUnmount(() => {
  controller?.abort();
});

const reviewRoute = computed(() =>
  reviewDocId.value ? `/docs/${encodeURIComponent(reviewDocId.value)}/review` : '/docs',
);

const workspaces = computed<WorkspaceCard[]>(() => [
  {
    to: '/chat',
    routeLabel: '/chat',
    title: '溯源问答与检索调试',
    summary:
      '多轮 SSE 流式对话（基础检索与深度思考 Agentic 模式），实时展示意图路由、术语命中、G1–G4 闸门核验，点击引用即刻翻页高亮原 PDF 区域。',
    capability: 'ES BM25 + Milvus Vector + HyDE + RRF + Rerank',
    icon: 'chat',
    primary: true,
  },
  {
    to: '/docs',
    routeLabel: '/docs',
    title: '文档上传与预处理中台',
    summary:
      '支持 PDF、Word、Excel、CSV、Markdown 上传去重与 ACL 权限配置，选择 4 类业务流水线异步解析，实时追踪阶段进度与质量门禁。',
    capability: 'sha256 去重 · 10 态状态机 · 质检与 Layout 重切片',
    icon: 'document',
    primary: false,
  },
  {
    to: reviewRoute.value,
    routeLabel: reviewDocId.value ? `/docs/${reviewDocId.value}/review` : '/docs/:id/review',
    title: '分块审核与 PDF 对照台',
    summary:
      '左右分栏同步对照原文 PDF 坐标与切片正文，支持质检异常确认、行内修订、相邻块合并、按偏移拆分与单块换档重解析。',
    capability: 'C1–C4 每页独立 pageSize 归一化高亮',
    icon: 'review',
    primary: false,
  },
  {
    to: '/eval',
    routeLabel: '/eval',
    title: '离线消融评测看板',
    summary:
      '对比 B0 至 B5 单变量递增实验的 Recall@5、Recall@10、MRR、NDCG@10 与拒答准确率，支持逐题 Diff 追溯、生成抽检与中断状态提示。',
    capability: 'B0 → B5 单变量对照 · 逐题 Diff 追溯',
    icon: 'chart',
    primary: false,
  },
]);
</script>

<template>
  <div class="kb-hero-wash min-h-screen bg-[var(--surface-canvas)] text-[var(--ink-primary)]">
    <header class="sticky top-0 z-20 border-b border-[var(--rule-hairline)] bg-[var(--surface-panel)]/95 backdrop-blur-sm">
      <div class="mx-auto flex h-[52px] max-w-6xl items-center justify-between gap-3 px-4 sm:px-6">
        <div class="flex items-center gap-2.5">
          <span class="flex h-8 w-8 items-center justify-center rounded-lg bg-gradient-to-br from-[#4f46e5] to-[#6d28d9] text-white shadow-[0_2px_6px_rgba(79,70,229,0.28)]">
            <AppIcon name="archive" :size="16" />
          </span>
          <div class="leading-tight">
            <span class="font-editorial block text-[14.5px] font-semibold">
              档案情报工作台
            </span>
            <span class="font-mono-data block text-[10px] text-[var(--ink-tertiary)]">
              RAG Workbench
            </span>
          </div>
        </div>

        <nav
          aria-label="主导航"
          class="flex items-center gap-1 rounded-full border border-[var(--rule-hairline)] bg-[var(--surface-recessed)]/80 p-1 text-[12.5px] font-medium"
        >
          <RouterLink
            to="/chat"
            class="rounded-full px-3 py-1 text-[var(--ink-secondary)] transition-colors hover:bg-[var(--surface-panel)] hover:text-[var(--accent-primary)]"
          >
            溯源问答
          </RouterLink>
          <RouterLink
            to="/docs"
            class="rounded-full px-3 py-1 text-[var(--ink-secondary)] transition-colors hover:bg-[var(--surface-panel)] hover:text-[var(--accent-primary)]"
          >
            文档中台
          </RouterLink>
          <RouterLink
            to="/eval"
            class="rounded-full px-3 py-1 text-[var(--ink-secondary)] transition-colors hover:bg-[var(--surface-panel)] hover:text-[var(--accent-primary)]"
          >
            离线评测
          </RouterLink>
        </nav>
      </div>
    </header>

    <main class="mx-auto max-w-6xl px-4 py-12 sm:px-6 lg:py-16">
      <section class="max-w-3xl pb-10">
        <div class="flex flex-wrap items-center gap-2">
          <span class="font-mono-data inline-flex items-center gap-1.5 rounded-full border border-[var(--accent-primary-border)] bg-[var(--accent-primary-soft)] px-3 py-1 text-[11px] font-medium text-[var(--accent-primary)]">
            <span class="h-1.5 w-1.5 rounded-full bg-[var(--accent-primary)]" />
            Enterprise Knowledge Base &amp; Verifiable RAG
          </span>
          <ArchivalBadge
            v-if="health"
            :tone="health.status === 'ready' ? 'success' : 'warn'"
            mono
          >
            后端 {{ health.status }} · {{ health.mode }} · 已索引 {{ health.indexedChunks }} 块
          </ArchivalBadge>
          <ArchivalBadge v-else-if="healthOffline" tone="neutral" mono>
            后端探针未连接
          </ArchivalBadge>
        </div>

        <h1 class="font-editorial mt-4 text-3xl font-semibold tracking-tight text-[var(--ink-primary)] sm:text-4xl">
          可追溯档案审阅与科研情报工作台
        </h1>
        <p class="mt-4 max-w-[66ch] text-[15px] leading-relaxed text-[var(--ink-secondary)]">
          面向工程规范、制度条款与跨页报表的端到端 RAG 审阅系统。将文档解析切片、人工质量审核、多路混合检索透明调试、PDF 坐标级引用高亮与离线消融评测整合于同一企业知识库工作台。
        </p>
        <div class="mt-7 flex flex-wrap items-center gap-3">
          <RouterLink
            to="/chat"
            class="inline-flex items-center gap-2 rounded-xl bg-[var(--accent-primary)] px-4.5 py-2.5 text-[13.5px] font-medium text-white shadow-[0_3px_10px_rgba(79,70,229,0.28)] transition-colors hover:bg-[var(--accent-primary-hover)]"
          >
            <AppIcon name="chat" :size="15" />
            进入溯源问答
            <AppIcon name="arrow-right" :size="14" />
          </RouterLink>
          <RouterLink
            to="/docs"
            class="inline-flex items-center gap-2 rounded-xl border border-[var(--rule-strong)] bg-[var(--surface-panel)] px-4.5 py-2.5 text-[13.5px] font-medium text-[var(--ink-primary)] shadow-2xs transition-colors hover:border-[var(--accent-primary-border)] hover:bg-[var(--accent-primary-soft)]/40 hover:text-[var(--accent-primary)]"
          >
            <AppIcon name="document" :size="15" />
            打开文档中台
          </RouterLink>
        </div>
      </section>

      <section aria-label="工作区入口" class="grid grid-cols-1 gap-4 md:grid-cols-2">
        <RouterLink
          v-for="ws in workspaces"
          :key="ws.title"
          :to="ws.to"
          class="group flex flex-col justify-between rounded-2xl border border-[var(--rule-hairline)] bg-[var(--surface-panel)] p-6 shadow-[var(--shadow-card)] transition-all hover:-translate-y-0.5 hover:border-[var(--accent-primary-border)] hover:shadow-[0_8px_24px_-8px_rgba(79,70,229,0.16)]"
        >
          <div>
            <div class="flex items-center justify-between gap-2">
              <span
                :class="[
                  'inline-flex h-10 w-10 items-center justify-center rounded-xl border transition-colors',
                  ws.primary
                    ? 'border-[var(--accent-primary-border)] bg-[var(--accent-primary-soft)] text-[var(--accent-primary)]'
                    : 'border-[var(--rule-hairline)] bg-[var(--surface-subtle)] text-[var(--ink-secondary)] group-hover:border-[var(--accent-primary-border)] group-hover:bg-[var(--accent-primary-soft)] group-hover:text-[var(--accent-primary)]',
                ]"
              >
                <AppIcon :name="ws.icon" :size="18" />
              </span>
              <span class="font-mono-data inline-flex max-w-[65%] items-center gap-1 truncate rounded-full bg-[var(--surface-subtle)] px-2.5 py-0.5 text-[11px] text-[var(--ink-tertiary)] transition-colors group-hover:bg-[var(--accent-primary-soft)] group-hover:text-[var(--accent-primary)]">
                <span class="truncate">{{ ws.routeLabel }}</span>
                <AppIcon name="arrow-right" :size="11" class="shrink-0" />
              </span>
            </div>
            <h2 class="font-editorial mt-4 text-[17.5px] font-semibold text-[var(--ink-primary)] transition-colors group-hover:text-[var(--accent-primary)]">
              {{ ws.title }}
            </h2>
            <p class="mt-2 text-[13px] leading-relaxed text-[var(--ink-secondary)]">
              {{ ws.summary }}
            </p>
          </div>
          <p class="font-mono-data mt-5 border-t border-[var(--rule-hairline)] pt-3 text-[11px] text-[var(--ink-tertiary)]">
            {{ ws.capability }}
          </p>
        </RouterLink>
      </section>
    </main>
  </div>
</template>
