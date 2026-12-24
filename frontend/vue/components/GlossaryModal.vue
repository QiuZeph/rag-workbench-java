<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue';
import type { GlossaryTerm } from '@/shared/contracts';
import { listGlossary, saveGlossaryTerm } from '@/lib/api-client';
import AppIcon from './AppIcon.vue';
import ArchivalBadge from './ArchivalBadge.vue';

const props = defineProps<{
  open: boolean;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
}>();

const terms = ref<GlossaryTerm[]>([]);
const loading = ref(false);
const errorMsg = ref<string | null>(null);
const domainFilter = ref('');

// Form state
const term = ref('');
const synonyms = ref('');
const definition = ref('');
const contextTags = ref('');
const domain = ref('电商运营');
const usageExample = ref('');
const saving = ref(false);

let loadController: AbortController | null = null;

async function loadTerms() {
  loadController?.abort();
  const controller = new AbortController();
  loadController = controller;
  loading.value = true;
  try {
    const { items } = await listGlossary(undefined, controller.signal);
    if (controller.signal.aborted) return;
    terms.value = items;
    errorMsg.value = null;
  } catch (err) {
    if (controller.signal.aborted) return;
    errorMsg.value = err instanceof Error ? err.message : '加载术语库失败';
  } finally {
    if (!controller.signal.aborted) loading.value = false;
  }
}

function handleKeyDown(event: KeyboardEvent) {
  if (event.key === 'Escape' && !saving.value) {
    emit('close');
  }
}

watch(
  () => props.open,
  (isOpen) => {
    if (isOpen) {
      void loadTerms();
      document.addEventListener('keydown', handleKeyDown);
    } else {
      loadController?.abort();
      document.removeEventListener('keydown', handleKeyDown);
    }
  },
  { immediate: true },
);

onBeforeUnmount(() => {
  loadController?.abort();
  document.removeEventListener('keydown', handleKeyDown);
});

const domains = computed(() => Array.from(new Set(terms.value.map((t) => t.domain))));
const filtered = computed(() =>
  domainFilter.value ? terms.value.filter((t) => t.domain === domainFilter.value) : terms.value,
);

async function handleCreate() {
  if (!term.value.trim() || !definition.value.trim() || !domain.value.trim()) return;
  saving.value = true;
  errorMsg.value = null;
  try {
    const synList = synonyms.value
      .split(/[,，、\s]+/)
      .map((s) => s.trim())
      .filter(Boolean);
    const tagList = contextTags.value
      .split(/[,，、\s]+/)
      .map((s) => s.trim())
      .filter(Boolean);
    await saveGlossaryTerm({
      term: term.value.trim(),
      synonyms: synList,
      definition: definition.value.trim(),
      contextTags: tagList,
      domain: domain.value.trim(),
      usageExample: usageExample.value.trim() || undefined,
    });
    term.value = '';
    synonyms.value = '';
    definition.value = '';
    contextTags.value = '';
    usageExample.value = '';
    await loadTerms();
  } catch (err) {
    errorMsg.value = err instanceof Error ? err.message : '保存术语失败';
  } finally {
    saving.value = false;
  }
}
</script>

<template>
  <div
    v-if="open"
    class="fixed inset-0 z-50 flex items-center justify-center bg-slate-950/35 p-4 backdrop-blur-[2px]"
    role="dialog"
    aria-modal="true"
    aria-labelledby="glossary-modal-title"
    @click.self="!saving && emit('close')"
  >
    <div class="flex max-h-[86vh] w-full max-w-3xl flex-col overflow-hidden rounded-2xl border border-[var(--rule-hairline)] bg-[var(--surface-panel)] shadow-[var(--shadow-modal)]">
      <div class="flex items-center justify-between border-b border-[var(--rule-hairline)] px-5 py-3.5">
        <div class="flex items-center gap-2.5">
          <span class="flex h-8 w-8 items-center justify-center rounded-lg bg-[var(--accent-primary-soft)] text-[var(--accent-primary)]">
            <AppIcon name="book" :size="16" />
          </span>
          <div>
            <h2
              id="glossary-modal-title"
              class="font-editorial text-[15.5px] font-semibold text-[var(--ink-primary)]"
            >
              领域术语词典与同义扩展库
            </h2>
            <p class="text-[11px] text-[var(--ink-tertiary)]">
              用于查询自动同义改写与对话中的术语悬浮释义
            </p>
          </div>
        </div>
        <button
          type="button"
          aria-label="关闭术语库弹窗"
          class="rounded-lg p-1.5 text-[var(--ink-secondary)] transition-colors hover:bg-[var(--surface-hover)] hover:text-[var(--ink-primary)]"
          @click="!saving && emit('close')"
        >
          <AppIcon name="close" :size="16" />
        </button>
      </div>

      <div class="grid min-h-0 flex-1 grid-cols-1 divide-y divide-[var(--rule-hairline)] overflow-hidden md:grid-cols-12 md:divide-x md:divide-y-0">
        <!-- Term list -->
        <div class="archival-scroll flex flex-col overflow-y-auto p-4 md:col-span-7">
          <div class="mb-3 flex items-center justify-between gap-2">
            <span class="font-mono-data text-[11px] font-medium text-[var(--ink-tertiary)]">
              共 {{ filtered.length }} 条术语
            </span>
            <select
              v-model="domainFilter"
              aria-label="按领域筛选术语"
              class="rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] px-2.5 py-1 text-[11.5px] text-[var(--ink-primary)]"
            >
              <option value="">全部领域</option>
              <option v-for="d in domains" :key="d" :value="d">
                {{ d }}
              </option>
            </select>
          </div>

          <p v-if="loading" class="py-10 text-center text-[12px] text-[var(--ink-secondary)]">
            正在读取术语词典…
          </p>
          <p v-else-if="filtered.length === 0" class="py-10 text-center text-[12px] text-[var(--ink-secondary)]">
            暂无术语条目，可在右侧新增。
          </p>
          <div v-else class="space-y-2.5">
            <div
              v-for="item in filtered"
              :key="item.id ?? `${item.domain}-${item.term}`"
              class="rounded-xl border border-[var(--rule-hairline)] bg-[var(--surface-subtle)] p-3 transition-colors hover:border-[var(--rule-strong)]"
            >
              <div class="flex flex-wrap items-center justify-between gap-2">
                <span class="text-[13px] font-semibold text-[var(--ink-primary)]">
                  {{ item.term }}
                </span>
                <ArchivalBadge tone="info">{{ item.domain }}</ArchivalBadge>
              </div>
              <p class="mt-1.5 text-[12px] leading-relaxed text-[var(--ink-secondary)]">
                {{ item.definition }}
              </p>
              <div v-if="item.synonyms.length > 0" class="mt-2 flex flex-wrap items-center gap-1">
                <span class="text-[11px] text-[var(--ink-tertiary)]">同义词：</span>
                <ArchivalBadge v-for="syn in item.synonyms" :key="syn" tone="neutral" mono>
                  {{ syn }}
                </ArchivalBadge>
              </div>
              <div v-if="item.contextTags.length > 0" class="mt-1.5 flex flex-wrap items-center gap-1.5">
                <span class="text-[11px] text-[var(--ink-tertiary)]">语境词：</span>
                <span
                  v-for="tag in item.contextTags"
                  :key="tag"
                  class="text-[11px] font-medium text-[var(--accent-primary)]"
                >
                  #{{ tag }}
                </span>
              </div>
            </div>
          </div>
        </div>

        <!-- Add/Update form -->
        <form
          class="archival-scroll flex flex-col gap-3 overflow-y-auto bg-[var(--surface-subtle)] p-4 text-[12px] md:col-span-5"
          @submit.prevent="handleCreate"
        >
          <h3 class="flex items-center gap-1.5 text-[13px] font-semibold text-[var(--ink-primary)]">
            <AppIcon name="plus" :size="14" class="text-[var(--accent-primary)]" />
            新增 / 更新术语
          </h3>

          <p
            v-if="errorMsg"
            class="rounded-lg border border-[var(--status-danger-border)] bg-[var(--status-danger-bg)] px-2.5 py-1.5 text-[11px] text-[var(--status-danger)]"
          >
            {{ errorMsg }}
          </p>

          <div>
            <label class="mb-1 block font-medium text-[var(--ink-secondary)]">标准术语 *</label>
            <input
              v-model="term"
              type="text"
              required
              placeholder="如：技术服务费"
              class="w-full rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-panel)] px-2.5 py-1.5 text-[var(--ink-primary)] focus:border-[var(--accent-primary)] focus:outline-none"
            />
          </div>

          <div>
            <label class="mb-1 block font-medium text-[var(--ink-secondary)]">所属领域 *</label>
            <input
              v-model="domain"
              type="text"
              required
              placeholder="如：电商运营"
              class="w-full rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-panel)] px-2.5 py-1.5 text-[var(--ink-primary)] focus:border-[var(--accent-primary)] focus:outline-none"
            />
          </div>

          <div>
            <label class="mb-1 block font-medium text-[var(--ink-secondary)]">
              同义词 / 缩写（逗号分隔）
            </label>
            <input
              v-model="synonyms"
              type="text"
              placeholder="如：类目佣金, 平台扣点, 抽佣"
              class="w-full rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-panel)] px-2.5 py-1.5 text-[var(--ink-primary)] focus:border-[var(--accent-primary)] focus:outline-none"
            />
          </div>

          <div>
            <label class="mb-1 block font-medium text-[var(--ink-secondary)]">术语释义 *</label>
            <textarea
              v-model="definition"
              rows="3"
              required
              placeholder="简要说明术语定义，将用于查询改写与对话悬浮释义"
              class="w-full rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-panel)] p-2 text-[var(--ink-primary)] focus:border-[var(--accent-primary)] focus:outline-none"
            />
          </div>

          <div>
            <label class="mb-1 block font-medium text-[var(--ink-secondary)]">
              语境标签（逗号分隔）
            </label>
            <input
              v-model="contextTags"
              type="text"
              placeholder="如：费率, 类目, 结算"
              class="w-full rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-panel)] px-2.5 py-1.5 text-[var(--ink-primary)] focus:border-[var(--accent-primary)] focus:outline-none"
            />
          </div>

          <div>
            <label class="mb-1 block font-medium text-[var(--ink-secondary)]">用例（可选）</label>
            <input
              v-model="usageExample"
              type="text"
              placeholder="如：查询数码家电类目的技术服务费率。"
              class="w-full rounded-lg border border-[var(--rule-hairline)] bg-[var(--surface-panel)] px-2.5 py-1.5 text-[var(--ink-primary)] focus:border-[var(--accent-primary)] focus:outline-none"
            />
          </div>

          <button
            type="submit"
            :disabled="saving"
            class="mt-1 rounded-lg bg-[var(--accent-primary)] py-2 text-[12px] font-medium text-white shadow-xs transition-colors hover:bg-[var(--accent-primary-hover)] disabled:opacity-50"
          >
            {{ saving ? '保存中…' : '保存术语' }}
          </button>
        </form>
      </div>
    </div>
  </div>
</template>
