<script setup lang="ts">
export type IconName =
  | 'archive'
  | 'document'
  | 'chat'
  | 'chart'
  | 'review'
  | 'upload'
  | 'search'
  | 'plus'
  | 'trash'
  | 'refresh'
  | 'check'
  | 'alert'
  | 'chevron-left'
  | 'chevron-right'
  | 'chevron-down'
  | 'arrow-right'
  | 'zoom-in'
  | 'zoom-out'
  | 'book'
  | 'sliders'
  | 'stop'
  | 'send'
  | 'close'
  | 'merge'
  | 'split'
  | 'panel-left'
  | 'panel-right'
  | 'target'
  | 'shield'
  | 'zap'
  | 'sparkles'
  | 'cpu'
  | 'filter'
  | 'database';

withDefaults(
  defineProps<{
    name: IconName;
    size?: number;
  }>(),
  {
    size: 16,
  },
);
</script>

<template>
  <svg
    :width="size"
    :height="size"
    viewBox="0 0 20 20"
    fill="none"
    stroke="currentColor"
    stroke-width="1.6"
    stroke-linecap="round"
    stroke-linejoin="round"
    aria-hidden="true"
  >
    <template v-if="name === 'archive'">
      <path d="M10 2.5 17 6.25 10 10 3 6.25 10 2.5Z" />
      <path d="m3 10.25 7 3.75 7-3.75" />
      <path d="m3 13.75 7 3.75 7-3.75" />
    </template>
    <template v-else-if="name === 'document'">
      <path d="M5.25 2.75h6.25L15.5 6.75v9.75a1.25 1.25 0 0 1-1.25 1.25h-9A1.25 1.25 0 0 1 4 16.5V4a1.25 1.25 0 0 1 1.25-1.25Z" />
      <path d="M11.5 2.75V6.5a.75.75 0 0 0 .75.75H15.5" />
      <path d="M7 10.75h6M7 13.75h3.75" />
    </template>
    <template v-else-if="name === 'chat'">
      <path d="M3.25 5a2 2 0 0 1 2-2h9.5a2 2 0 0 1 2 2v6.75a2 2 0 0 1-2 2H8.6l-3.6 2.85v-2.85h-.25a1.5 1.5 0 0 1-1.5-1.5V5Z" />
      <path d="M6.75 7.5h6.5M6.75 10.25h4" />
    </template>
    <template v-else-if="name === 'chart'">
      <path d="M3 16.5h14" />
      <rect x="4.5" y="10.25" width="2.5" height="6.25" rx="0.75" />
      <rect x="8.75" y="6.25" width="2.5" height="10.25" rx="0.75" />
      <rect x="13" y="3.25" width="2.5" height="13.25" rx="0.75" />
    </template>
    <template v-else-if="name === 'review'">
      <rect x="2.5" y="3" width="6.5" height="14" rx="1.25" />
      <rect x="11" y="3" width="6.5" height="14" rx="1.25" />
      <path d="M4.5 7.25h2.5M4.5 10.25h2.5M13 7.25h2.5M13 10.25h2.5M13 13.25h2.5" />
    </template>
    <template v-else-if="name === 'upload'">
      <path d="M10 12.75V3.75" />
      <path d="M6.5 7.25 10 3.75l3.5 3.5" />
      <path d="M3.5 13v2.25a1.25 1.25 0 0 0 1.25 1.25h10.5a1.25 1.25 0 0 0 1.25-1.25V13" />
    </template>
    <template v-else-if="name === 'search'">
      <circle cx="9" cy="9" r="5.5" />
      <path d="m13.2 13.2 3.8 3.8" />
    </template>
    <template v-else-if="name === 'plus'">
      <path d="M10 4v12M4 10h12" />
    </template>
    <template v-else-if="name === 'trash'">
      <path d="M3.5 5.5h13" />
      <path d="M7.5 5.5V4a1 1 0 0 1 1-1h3a1 1 0 0 1 1 1v1.5" />
      <path d="M5.5 5.5 6.25 15.8a1.2 1.2 0 0 0 1.2 1.1h5.1a1.2 1.2 0 0 0 1.2-1.1L14.5 5.5" />
    </template>
    <template v-else-if="name === 'refresh'">
      <path d="M16 10a6 6 0 1 1-1.75-4.24" />
      <path d="M16 4v3.5h-3.5" />
    </template>
    <template v-else-if="name === 'check'">
      <path d="m4.5 10.5 3.5 3.5 7.5-8" />
    </template>
    <template v-else-if="name === 'alert'">
      <path d="M10 3.25 17 16H3L10 3.25Z" />
      <path d="M10 8v3.5M10 14h.01" />
    </template>
    <template v-else-if="name === 'chevron-left'">
      <path d="m12 4.5-5.5 5.5L12 15.5" />
    </template>
    <template v-else-if="name === 'chevron-right'">
      <path d="m8 4.5 5.5 5.5L8 15.5" />
    </template>
    <template v-else-if="name === 'chevron-down'">
      <path d="m5 7.75 5 5 5-5" />
    </template>
    <template v-else-if="name === 'arrow-right'">
      <path d="M4 10h12" />
      <path d="m11.5 5.5 4.5 4.5-4.5 4.5" />
    </template>
    <template v-else-if="name === 'zoom-in'">
      <circle cx="9" cy="9" r="5.5" />
      <path d="m13.2 13.2 3.8 3.8M9 6.5v5M6.5 9h5" />
    </template>
    <template v-else-if="name === 'zoom-out'">
      <circle cx="9" cy="9" r="5.5" />
      <path d="m13.2 13.2 3.8 3.8M6.5 9h5" />
    </template>
    <template v-else-if="name === 'book'">
      <path d="M3.5 4.5A1.5 1.5 0 0 1 5 3h4.5a1.5 1.5 0 0 1 1.5 1.5V16a1.5 1.5 0 0 0-1.5-1.5H5A1.5 1.5 0 0 0 3.5 16V4.5Z" />
      <path d="M16.5 4.5A1.5 1.5 0 0 0 15 3h-3.5A1.5 1.5 0 0 0 10 4.5V16a1.5 1.5 0 0 1 1.5-1.5H15a1.5 1.5 0 0 1 1.5 1.5V4.5Z" />
    </template>
    <template v-else-if="name === 'sliders'">
      <path d="M3.5 5.5h13M3.5 10h13M3.5 14.5h13" />
      <circle cx="7" cy="5.5" r="1.5" fill="var(--surface-panel)" />
      <circle cx="13" cy="10" r="1.5" fill="var(--surface-panel)" />
      <circle cx="8.5" cy="14.5" r="1.5" fill="var(--surface-panel)" />
    </template>
    <template v-else-if="name === 'stop'">
      <rect x="5" y="5" width="10" height="10" rx="2" fill="currentColor" />
    </template>
    <template v-else-if="name === 'send'">
      <path d="M16.5 3.5 9.5 10.5" />
      <path d="m16.5 3.5-4.75 13-2.25-6-6-2.25 13-4.75Z" />
    </template>
    <template v-else-if="name === 'close'">
      <path d="m5 5 10 10M15 5 5 15" />
    </template>
    <template v-else-if="name === 'merge'">
      <path d="M5 4v3.5a2.5 2.5 0 0 0 2.5 2.5H10" />
      <path d="M15 4v3.5a2.5 2.5 0 0 1-2.5 2.5H10v6" />
      <path d="m7.5 13.5 2.5 2.5 2.5-2.5" />
    </template>
    <template v-else-if="name === 'split'">
      <path d="M10 16v-5.5" />
      <path d="M10 10.5 5 5.5M10 10.5l5-5" />
      <path d="M5 9V5.5h3.5M15 9V5.5h-3.5" />
    </template>
    <template v-else-if="name === 'panel-left'">
      <rect x="2.75" y="3.25" width="14.5" height="13.5" rx="2" />
      <path d="M7.5 3.25v13.5" />
    </template>
    <template v-else-if="name === 'panel-right'">
      <rect x="2.75" y="3.25" width="14.5" height="13.5" rx="2" />
      <path d="M12.5 3.25v13.5" />
    </template>
    <template v-else-if="name === 'target'">
      <circle cx="10" cy="10" r="6" />
      <circle cx="10" cy="10" r="2.25" />
      <path d="M10 2v2M10 16v2M2 10h2M16 10h2" />
    </template>
    <template v-else-if="name === 'shield'">
      <path d="M10 2.75 16 5.25v4.5c0 3.75-2.55 6.45-6 7.5-3.45-1.05-6-3.75-6-7.5v-4.5L10 2.75Z" />
      <path d="M7.5 10.25 9.25 12l3.5-3.75" />
    </template>
    <template v-else-if="name === 'zap'">
      <path d="M11 2.75 4.75 11h4.75L9 17.25 15.25 9H10.5L11 2.75Z" />
    </template>
    <template v-else-if="name === 'sparkles'">
      <path d="M10 2.75 11.6 7.4 16.25 9 11.6 10.6 10 15.25 8.4 10.6 3.75 9 8.4 7.4 10 2.75Z" />
      <path d="M15.25 3.5v2M14.25 4.5h2M4.75 14v2M3.75 15h2" />
    </template>
    <template v-else-if="name === 'cpu'">
      <rect x="5.5" y="5.5" width="9" height="9" rx="1.5" />
      <rect x="8.25" y="8.25" width="3.5" height="3.5" rx="0.5" />
      <path d="M8 3v2.5M12 3v2.5M8 14.5V17M12 14.5V17M3 8h2.5M3 12h2.5M14.5 8H17M14.5 12H17" />
    </template>
    <template v-else-if="name === 'filter'">
      <path d="M3.25 4.5h13.5l-5.25 6.25v4.5l-3 1.5v-6L3.25 4.5Z" />
    </template>
    <template v-else-if="name === 'database'">
      <ellipse cx="10" cy="5" rx="6" ry="2.25" />
      <path d="M4 5v5c0 1.24 2.69 2.25 6 2.25S16 11.24 16 10V5" />
      <path d="M4 10v5c0 1.24 2.69 2.25 6 2.25S16 16.24 16 15v-5" />
    </template>
  </svg>
</template>
