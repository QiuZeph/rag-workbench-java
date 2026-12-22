<script setup lang="ts">
import { computed } from 'vue';
import type { GateResult } from '@/shared/contracts';
import ArchivalBadge, { type BadgeTone } from './ArchivalBadge.vue';

const props = defineProps<{
  label: string;
  result: GateResult;
}>();

const tone = computed<BadgeTone>(() =>
  props.result === 'pass' ? 'success' : props.result === 'fail' ? 'danger' : 'neutral',
);
const symbol = computed(() =>
  props.result === 'pass' ? '通过' : props.result === 'fail' ? '未过' : '跳过',
);
</script>

<template>
  <ArchivalBadge :tone="tone" mono>
    <span>{{ label }}</span>
    <span class="opacity-75">{{ symbol }}</span>
  </ArchivalBadge>
</template>
