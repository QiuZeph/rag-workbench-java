<script setup lang="ts">
import { computed } from 'vue';
import type { DocumentStatus } from '@/shared/contracts';
import { DOCUMENT_STATUS_META } from '@/lib/format';
import ArchivalBadge from './ArchivalBadge.vue';

const props = defineProps<{
  status: DocumentStatus;
}>();

const meta = computed(
  () => DOCUMENT_STATUS_META[props.status] ?? { label: props.status, tone: 'neutral' as const },
);
const pulsing = computed(() => props.status === 'parsing' || props.status === 'indexing');
const dotClass = computed(() => {
  switch (meta.value.tone) {
    case 'success':
      return 'bg-[var(--status-verified)]';
    case 'info':
      return 'bg-[var(--status-reference)]';
    case 'warn':
      return 'bg-[var(--status-warn)]';
    case 'danger':
      return 'bg-[var(--status-danger)]';
    default:
      return 'bg-[var(--ink-tertiary)]';
  }
});
</script>

<template>
  <ArchivalBadge :tone="meta.tone">
    <span :class="['h-1.5 w-1.5 rounded-full', dotClass, pulsing ? 'animate-pulse' : '']" />
    {{ meta.label }}
  </ArchivalBadge>
</template>
