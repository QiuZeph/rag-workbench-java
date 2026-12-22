<script setup lang="ts">
export type BadgeTone = 'neutral' | 'info' | 'warn' | 'success' | 'danger' | 'amber' | 'accent';

const TONE_CLASS: Record<BadgeTone, string> = {
  neutral: 'bg-[var(--surface-recessed)] text-[var(--ink-secondary)] border-[var(--rule-hairline)]',
  info: 'bg-[var(--status-reference-bg)] text-[var(--status-reference)] border-[var(--status-reference-border)]',
  warn: 'bg-[var(--status-warn-bg)] text-[var(--status-warn)] border-[var(--status-warn-border)]',
  success: 'bg-[var(--status-verified-bg)] text-[var(--status-verified)] border-[var(--status-verified-border)]',
  danger: 'bg-[var(--status-danger-bg)] text-[var(--status-danger)] border-[var(--status-danger-border)]',
  amber: 'bg-[var(--accent-primary-soft)] text-[var(--accent-primary)] border-[var(--accent-primary-border)]',
  accent: 'bg-[var(--accent-primary-soft)] text-[var(--accent-primary)] border-[var(--accent-primary-border)]',
};

withDefaults(
  defineProps<{
    tone?: BadgeTone;
    mono?: boolean;
  }>(),
  {
    tone: 'neutral',
    mono: false,
  },
);
</script>

<template>
  <span
    :class="[
      'inline-flex items-center gap-1 rounded-full border px-2 py-0.5 text-[11px] leading-tight font-medium',
      TONE_CLASS[tone],
      mono ? 'font-mono-data' : '',
    ]"
  >
    <slot />
  </span>
</template>
