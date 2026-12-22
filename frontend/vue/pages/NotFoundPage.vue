<script setup lang="ts">
import { RouterLink } from 'vue-router';
import AppIcon from '@vue-app/components/AppIcon.vue';
</script>

<template>
  <div class="mx-auto flex max-w-lg flex-1 flex-col items-center justify-center px-6 py-20 text-center">
    <span class="flex h-12 w-12 items-center justify-center rounded-2xl bg-[var(--accent-primary-soft)] text-[var(--accent-primary)]">
      <AppIcon name="alert" :size="22" />
    </span>
    <h1 class="font-editorial mt-4 text-xl font-semibold text-[var(--ink-primary)]">
      未找到对应工作区页面
    </h1>
    <p class="mt-2 text-[13px] text-[var(--ink-secondary)]">
      当前路径不存在或已变更，请返回工作台首页或进入溯源问答。
    </p>
    <div class="mt-6 flex items-center gap-3">
      <RouterLink
        to="/"
        class="rounded-xl border border-[var(--rule-strong)] bg-[var(--surface-panel)] px-4 py-2 text-[13px] font-medium text-[var(--ink-primary)] hover:border-[var(--accent-primary-border)] hover:text-[var(--accent-primary)]"
      >
        返回首页
      </RouterLink>
      <RouterLink
        to="/chat"
        class="rounded-xl bg-[var(--accent-primary)] px-4 py-2 text-[13px] font-medium text-white hover:bg-[var(--accent-primary-hover)]"
      >
        进入溯源问答
      </RouterLink>
    </div>
  </div>
</template>
