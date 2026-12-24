<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import type { ChunkPosition } from '@/shared/contracts';
import { fetchBackend, getDocumentFileUrl } from '@/lib/api-client';
import { normalizeBBox, uniqueSortedPages } from '@/lib/format';
import AppIcon from './AppIcon.vue';
import ArchivalBadge from './ArchivalBadge.vue';

interface PdfViewportLike {
  width: number;
  height: number;
}

interface PdfRenderTaskLike {
  promise: Promise<void>;
  cancel: () => void;
}

interface PdfPageLike {
  getViewport: (params: { scale: number }) => PdfViewportLike;
  render: (params: {
    canvasContext: CanvasRenderingContext2D;
    viewport: PdfViewportLike;
    transform?: number[];
  }) => PdfRenderTaskLike;
}

interface PdfDocumentLike {
  numPages: number;
  getPage: (pageNumber: number) => Promise<PdfPageLike>;
  destroy: () => Promise<void>;
}

const props = withDefaults(
  defineProps<{
    docId: string | null;
    docName?: string;
    isPdf?: boolean;
    positions: ChunkPosition[];
    focusKey?: string | number;
    excerpt?: string;
    headingPath?: string[];
    imageUrl?: string | null;
    highlightLabel?: string;
  }>(),
  {
    docName: undefined,
    isPdf: true,
    focusKey: undefined,
    excerpt: undefined,
    headingPath: undefined,
    imageUrl: null,
    highlightLabel: undefined,
  },
);

const MIN_ZOOM = 0.5;
const MAX_ZOOM = 2.5;
const ZOOM_STEP = 0.2;

const containerRef = ref<HTMLDivElement | null>(null);
const canvasRef = ref<HTMLCanvasElement | null>(null);

let pdfDocRef: PdfDocumentLike | null = null;
let renderTaskRef: PdfRenderTaskLike | null = null;
let loadAbortController: AbortController | null = null;
let loadSeq = 0;
let renderSeq = 0;
let resizeObserver: ResizeObserver | null = null;

const pdfReadyDocId = ref<string | null>(null);
const numPages = ref(0);
const currentPage = ref(1);
const fitWidth = ref(true);
const manualScale = ref(1);
const containerWidth = ref(560);
const renderedSize = ref<{ width: number; height: number } | null>(null);
const activeScale = ref(1);
const loadingPdf = ref(false);
const renderingPage = ref(false);
const pdfError = ref<string | null>(null);

const spanPages = computed(() => uniqueSortedPages(props.positions));
const firstPositionPage = computed(() =>
  props.positions.length > 0 ? props.positions[0].page : null,
);

const pageOverlays = computed(() => {
  if (props.positions.length === 0) return [];
  const results: Array<{
    index: number;
    position: ChunkPosition;
    box: NonNullable<ReturnType<typeof normalizeBBox>>;
  }> = [];
  for (let i = 0; i < props.positions.length; i += 1) {
    const pos = props.positions[i];
    if (pos.page !== currentPage.value) continue;
    const box = normalizeBBox(pos);
    if (box) {
      results.push({ index: i, position: pos, box });
    }
  }
  return results;
});

watch(
  [firstPositionPage, () => props.focusKey, () => props.docId],
  ([firstPage]) => {
    if (firstPage && firstPage >= 1) {
      currentPage.value = firstPage;
    }
  },
  { immediate: true },
);

function cancelRenderTask() {
  if (renderTaskRef) {
    try {
      renderTaskRef.cancel();
    } catch {
      // ignore cancellation error
    }
    renderTaskRef = null;
  }
}

async function destroyPdfDoc() {
  if (pdfDocRef) {
    const prev = pdfDocRef;
    pdfDocRef = null;
    await prev.destroy().catch(() => undefined);
  }
}

async function loadPdf() {
  const seq = ++loadSeq;
  loadAbortController?.abort();
  cancelRenderTask();
  await destroyPdfDoc();

  pdfReadyDocId.value = null;
  numPages.value = 0;
  renderedSize.value = null;
  pdfError.value = null;

  if (!props.docId || !props.isPdf) {
    loadingPdf.value = false;
    return;
  }

  const abortController = new AbortController();
  loadAbortController = abortController;
  loadingPdf.value = true;

  try {
    const res = await fetchBackend(getDocumentFileUrl(props.docId), {
      signal: abortController.signal,
      cache: 'no-store',
    });
    if (!res.ok) {
      throw new Error(`无法加载原文件（HTTP ${res.status}）`);
    }
    const contentType = res.headers.get('content-type') || '';
    const buffer = await res.arrayBuffer();
    if (seq !== loadSeq || abortController.signal.aborted) return;

    if (
      contentType &&
      !contentType.includes('pdf') &&
      !props.docName?.toLowerCase().endsWith('.pdf')
    ) {
      throw new Error('当前文档非 PDF 格式，已切换为文本摘录视图。');
    }

    const pdfjs = await import('pdfjs-dist');
    if (seq !== loadSeq || abortController.signal.aborted) return;
    pdfjs.GlobalWorkerOptions.workerSrc = '/pdf.worker.min.mjs';

    const loadingTask = pdfjs.getDocument({ data: new Uint8Array(buffer) });
    const pdfDoc = (await loadingTask.promise) as unknown as PdfDocumentLike;
    if (seq !== loadSeq || abortController.signal.aborted) {
      await pdfDoc.destroy().catch(() => undefined);
      return;
    }

    pdfDocRef = pdfDoc;
    numPages.value = pdfDoc.numPages;
    pdfReadyDocId.value = props.docId;
    const target = firstPositionPage.value ?? currentPage.value;
    currentPage.value = Math.min(Math.max(1, target), pdfDoc.numPages);
  } catch (err) {
    if (seq !== loadSeq || abortController.signal.aborted) return;
    pdfError.value = err instanceof Error ? err.message : 'PDF 渲染初始化失败';
  } finally {
    if (seq === loadSeq) {
      loadingPdf.value = false;
    }
  }
}

async function renderPage() {
  const seq = ++renderSeq;
  await nextTick();
  const pdfDoc = pdfDocRef;
  const canvas = canvasRef.value;
  if (!pdfDoc || !canvas || pdfReadyDocId.value !== props.docId || numPages.value === 0) return;

  const safePage = Math.min(Math.max(1, currentPage.value), numPages.value);
  renderingPage.value = true;
  cancelRenderTask();

  try {
    const page = await pdfDoc.getPage(safePage);
    if (seq !== renderSeq) return;

    const baseViewport = page.getViewport({ scale: 1 });
    const computedScale = fitWidth.value
      ? Math.max(0.4, Math.min(2.2, containerWidth.value / baseViewport.width))
      : manualScale.value;

    const viewport = page.getViewport({ scale: computedScale });
    const dpr = typeof window !== 'undefined' ? Math.min(window.devicePixelRatio || 1, 2) : 1;

    canvas.width = Math.floor(viewport.width * dpr);
    canvas.height = Math.floor(viewport.height * dpr);
    canvas.style.width = `${viewport.width}px`;
    canvas.style.height = `${viewport.height}px`;

    const ctx = canvas.getContext('2d');
    if (!ctx) return;
    ctx.setTransform(1, 0, 0, 1, 0, 0);
    ctx.clearRect(0, 0, canvas.width, canvas.height);

    const task = page.render({
      canvasContext: ctx,
      viewport,
      transform: dpr !== 1 ? [dpr, 0, 0, dpr, 0, 0] : undefined,
    });
    renderTaskRef = task;
    await task.promise;

    if (seq === renderSeq) {
      renderedSize.value = { width: viewport.width, height: viewport.height };
      activeScale.value = computedScale;
    }
  } catch (err) {
    const name = err instanceof Error ? err.name : '';
    if (name === 'RenderingCancelledException' || seq !== renderSeq) return;
    pdfError.value = err instanceof Error ? err.message : 'PDF 页面渲染失败';
  } finally {
    if (seq === renderSeq) {
      renderingPage.value = false;
    }
  }
}

watch(
  [() => props.docId, () => props.isPdf, () => props.docName],
  () => {
    void loadPdf();
  },
  { immediate: true },
);

watch(
  [pdfReadyDocId, () => props.docId, numPages, currentPage, fitWidth, manualScale, containerWidth],
  () => {
    void renderPage();
  },
);

function attachResizeObserver() {
  resizeObserver?.disconnect();
  resizeObserver = null;
  const el = containerRef.value;
  if (!el || typeof ResizeObserver === 'undefined') return;
  resizeObserver = new ResizeObserver((entries) => {
    const entry = entries[0];
    if (!entry) return;
    const nextWidth = Math.max(240, Math.floor(entry.contentRect.width - 32));
    if (Math.abs(containerWidth.value - nextWidth) > 4) {
      containerWidth.value = nextWidth;
    }
  });
  resizeObserver.observe(el);
}

onMounted(attachResizeObserver);
watch(containerRef, attachResizeObserver);

onBeforeUnmount(() => {
  loadSeq += 1;
  renderSeq += 1;
  loadAbortController?.abort();
  cancelRenderTask();
  resizeObserver?.disconnect();
  void destroyPdfDoc();
});

function handlePrevPage() {
  currentPage.value = Math.max(1, currentPage.value - 1);
}

function handleNextPage() {
  currentPage.value = Math.min(Math.max(1, numPages.value), currentPage.value + 1);
}

function handleZoomOut() {
  fitWidth.value = false;
  manualScale.value = Math.max(MIN_ZOOM, Number((manualScale.value - ZOOM_STEP).toFixed(2)));
}

function handleZoomIn() {
  fitWidth.value = false;
  manualScale.value = Math.min(MAX_ZOOM, Number((manualScale.value + ZOOM_STEP).toFixed(2)));
}

function handleFitWidth() {
  fitWidth.value = true;
}
</script>

<template>
  <div
    v-if="!docId"
    class="flex h-full flex-col items-center justify-center bg-[var(--surface-canvas)] p-6 text-center"
  >
    <div class="max-w-xs space-y-2.5 rounded-xl border border-dashed border-[var(--rule-strong)] bg-[var(--surface-panel)] p-6">
      <span class="mx-auto flex h-10 w-10 items-center justify-center rounded-xl bg-[var(--accent-primary-soft)] text-[var(--accent-primary)]">
        <AppIcon name="target" :size="18" />
      </span>
      <p class="font-editorial text-[14.5px] font-semibold text-[var(--ink-primary)]">
        等待选择溯源目标
      </p>
      <p class="text-[12px] leading-relaxed text-[var(--ink-secondary)]">
        点击对话中的引用编号（如 [1]）或分块列表条目，此处将自动定位对应原页并高亮坐标区域。
      </p>
    </div>
  </div>

  <div v-else class="flex h-full min-h-0 flex-col bg-[var(--surface-recessed)]/75">
    <!-- Toolbar -->
    <div class="flex flex-wrap items-center justify-between gap-2 border-b border-[var(--rule-hairline)] bg-[var(--surface-panel)] px-3 py-2">
      <div class="flex min-w-0 items-center gap-2">
        <span class="flex h-6 w-6 shrink-0 items-center justify-center rounded-md bg-[var(--accent-primary-soft)] text-[var(--accent-primary)]">
          <AppIcon name="target" :size="13" />
        </span>
        <span
          class="truncate text-[12px] font-semibold text-[var(--ink-primary)]"
          :title="docName ?? docId"
        >
          {{ docName ?? docId }}
        </span>
        <ArchivalBadge v-if="highlightLabel" tone="accent" mono>
          {{ highlightLabel }}
        </ArchivalBadge>
      </div>

      <div
        v-if="isPdf && numPages > 0"
        class="flex items-center gap-1 rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] p-0.5"
      >
        <button
          type="button"
          :disabled="currentPage <= 1"
          aria-label="上一页"
          class="rounded-md p-1 text-[var(--ink-secondary)] transition-colors hover:bg-[var(--surface-panel)] hover:text-[var(--ink-primary)] disabled:opacity-35"
          @click="handlePrevPage"
        >
          <AppIcon name="chevron-left" :size="13" />
        </button>
        <span class="font-mono-data px-1.5 text-[11px] font-medium text-[var(--ink-primary)]">
          {{ currentPage }} / {{ numPages }}
        </span>
        <button
          type="button"
          :disabled="currentPage >= numPages"
          aria-label="下一页"
          class="rounded-md p-1 text-[var(--ink-secondary)] transition-colors hover:bg-[var(--surface-panel)] hover:text-[var(--ink-primary)] disabled:opacity-35"
          @click="handleNextPage"
        >
          <AppIcon name="chevron-right" :size="13" />
        </button>

        <span class="mx-0.5 h-3.5 w-px bg-[var(--rule-hairline)]" />

        <button
          type="button"
          aria-label="缩小"
          class="rounded-md p-1 text-[var(--ink-secondary)] transition-colors hover:bg-[var(--surface-panel)] hover:text-[var(--ink-primary)]"
          @click="handleZoomOut"
        >
          <AppIcon name="zoom-out" :size="13" />
        </button>
        <span class="font-mono-data w-10 text-center text-[11px] text-[var(--ink-secondary)]">
          {{ Math.round(activeScale * 100) }}%
        </span>
        <button
          type="button"
          aria-label="放大"
          class="rounded-md p-1 text-[var(--ink-secondary)] transition-colors hover:bg-[var(--surface-panel)] hover:text-[var(--ink-primary)]"
          @click="handleZoomIn"
        >
          <AppIcon name="zoom-in" :size="13" />
        </button>
        <button
          type="button"
          :class="[
            'ml-0.5 rounded-md px-2 py-0.5 text-[11px] font-medium transition-colors',
            fitWidth
              ? 'bg-[var(--accent-primary)] text-white shadow-xs'
              : 'text-[var(--ink-secondary)] hover:bg-[var(--surface-panel)] hover:text-[var(--ink-primary)]',
          ]"
          @click="handleFitWidth"
        >
          适宽
        </button>
      </div>
    </div>

    <!-- Cross-page jump chips OR no-position notice -->
    <div
      v-if="positions.length === 0"
      class="flex items-start gap-2 border-b border-[var(--status-warn-border)] bg-[var(--status-warn-bg)] px-3 py-2 text-[12px] text-[var(--status-warn)]"
    >
      <AppIcon name="alert" :size="14" class="mt-0.5 shrink-0" />
      <span>该片段无 PDF 坐标，仅展示文本摘录</span>
    </div>
    <div
      v-else
      class="flex flex-wrap items-center justify-between gap-2 border-b border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-3 py-1.5"
    >
      <div class="flex flex-wrap items-center gap-1.5">
        <span class="text-[11px] font-medium text-[var(--ink-tertiary)]">
          {{ spanPages.length > 1 ? '跨页定位' : '坐标定位' }}
        </span>
        <button
          v-for="pg in spanPages"
          :key="pg"
          type="button"
          :class="[
            'font-mono-data rounded-full border px-2.5 py-0.5 text-[11px] transition-colors',
            pg === currentPage
              ? 'border-[var(--accent-primary-border)] bg-[var(--accent-primary-soft)] font-semibold text-[var(--accent-primary)]'
              : 'border-[var(--rule-hairline)] bg-[var(--surface-panel)] text-[var(--ink-secondary)] hover:border-[var(--rule-strong)] hover:text-[var(--ink-primary)]',
          ]"
          @click="currentPage = pg"
        >
          第 {{ pg }} 页
        </button>
      </div>
      <span
        v-if="pageOverlays.length > 0"
        class="font-mono-data text-[10px] text-[var(--ink-tertiary)]"
      >
        页面尺寸 {{ pageOverlays[0].position.pageSize[0].toFixed(1) }}×{{
          pageOverlays[0].position.pageSize[1].toFixed(1)
        }}
        pt · {{ pageOverlays.length }} 框
      </span>
    </div>

    <!-- Viewport -->
    <div ref="containerRef" class="archival-scroll relative min-h-0 flex-1 overflow-auto p-4">
      <!-- Bound extracted image if present -->
      <div
        v-if="imageUrl"
        class="mb-3 rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-panel)] p-3 shadow-[var(--shadow-card)]"
      >
        <div class="mb-1.5 flex items-center justify-between text-[11px] text-[var(--ink-secondary)]">
          <span class="font-medium">绑定解析插图</span>
          <span class="font-mono-data text-[10px] text-[var(--ink-tertiary)]">
            {{ imageUrl }}
          </span>
        </div>
        <img
          :src="imageUrl"
          alt="引用绑定图像"
          class="max-h-48 w-auto rounded-md border border-[var(--rule-hairline)] object-contain"
        />
      </div>

      <!-- PDF Canvas + Normalized BBox Overlay -->
      <div v-if="isPdf && !pdfError" class="flex flex-col items-center">
        <div
          v-if="loadingPdf"
          class="flex h-64 w-full items-center justify-center rounded-xl border border-[var(--rule-hairline)] bg-[var(--surface-panel)] text-[12px] text-[var(--ink-secondary)]"
        >
          正在加载 PDF 原件…
        </div>
        <div
          v-else
          class="relative inline-block overflow-hidden rounded-md border border-[var(--rule-strong)]/80 bg-white shadow-[0_6px_22px_rgba(15,23,42,0.10)]"
          :style="
            renderedSize
              ? { width: `${renderedSize.width}px`, height: `${renderedSize.height}px` }
              : undefined
          "
        >
          <canvas ref="canvasRef" class="block" />

          <div
            v-if="renderedSize && pageOverlays.length > 0"
            class="pointer-events-none absolute inset-0"
            aria-label="PDF 溯源高亮区域"
          >
            <div
              v-for="item in pageOverlays"
              :key="`${focusKey ?? 'k'}-${item.position.page}-${item.index}-${item.position.rect.join(',')}`"
              class="bbox-highlight pointer-events-auto absolute"
              :style="{
                left: `${item.box.leftPct}%`,
                top: `${item.box.topPct}%`,
                width: `${item.box.widthPct}%`,
                height: `${item.box.heightPct}%`,
              }"
              :title="`第 ${item.position.page} 页 · 区域 [${item.position.rect.map((v) => v.toFixed(1)).join(', ')}] pt · 页面尺寸 [${item.position.pageSize.map((v) => v.toFixed(1)).join(', ')}] pt`"
            >
              <span class="font-mono-data absolute -top-5 left-0 whitespace-nowrap rounded bg-[var(--accent-primary)] px-1.5 py-0.5 text-[10px] font-semibold text-white shadow-xs">
                {{ highlightLabel ? `${highlightLabel} ` : '' }}第 {{ item.position.page }} 页
              </span>
            </div>
          </div>

          <div
            v-if="renderingPage"
            class="absolute inset-0 flex items-center justify-center bg-white/70 text-[12px] font-medium text-[var(--ink-secondary)] backdrop-blur-[1px]"
          >
            渲染第 {{ currentPage }} 页…
          </div>
        </div>
      </div>

      <!-- Non-PDF or fallback text excerpt view -->
      <div
        v-else
        class="rounded-xl border border-[var(--rule-hairline)] bg-[var(--surface-panel)] p-4 shadow-[var(--shadow-card)]"
      >
        <div class="mb-2 flex items-center justify-between border-b border-[var(--rule-hairline)] pb-2">
          <span class="text-[12px] font-semibold text-[var(--ink-primary)]">文本摘录视图</span>
          <span v-if="pdfError" class="text-[11px] text-[var(--ink-tertiary)]">
            {{ pdfError }}
          </span>
        </div>
        <p
          v-if="headingPath && headingPath.length > 0"
          class="font-mono-data mb-2 text-[11px] text-[var(--ink-tertiary)]"
        >
          {{ headingPath.join(' / ') }}
        </p>
        <pre class="max-w-full whitespace-pre-wrap break-words font-sans text-[13px] leading-relaxed text-[var(--ink-primary)]">{{ excerpt || '暂无可展示文本摘录。' }}</pre>
      </div>

      <!-- Excerpt footnote beneath PDF when positions are empty -->
      <div
        v-if="isPdf && !pdfError && positions.length === 0 && excerpt"
        class="mt-4 rounded-xl border border-[var(--rule-hairline)] bg-[var(--surface-panel)] p-3.5 shadow-[var(--shadow-card)]"
      >
        <p
          v-if="headingPath && headingPath.length > 0"
          class="font-mono-data mb-1.5 text-[11px] text-[var(--ink-tertiary)]"
        >
          {{ headingPath.join(' / ') }}
        </p>
        <p class="whitespace-pre-wrap text-[12px] leading-relaxed text-[var(--ink-primary)]">
          {{ excerpt }}
        </p>
      </div>
    </div>
  </div>
</template>
