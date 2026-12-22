import { fileURLToPath, URL } from 'node:url';
import { defineConfig } from 'vite';
import vue from '@vitejs/plugin-vue';
import { createBackendProxy } from './vue/proxy-config.mjs';

export default defineConfig({
  appType: 'spa',
  plugins: [vue()],
  publicDir: 'public',
  resolve: {
    alias: {
      '@': fileURLToPath(new URL('./', import.meta.url)),
      '@vue-app': fileURLToPath(new URL('./vue', import.meta.url)),
    },
  },
  server: {
    host: '127.0.0.1',
    port: 3101,
    proxy: createBackendProxy(),
  },
  preview: {
    host: '127.0.0.1',
    port: 3101,
    proxy: createBackendProxy(),
  },
  build: {
    outDir: 'dist-vue',
    emptyOutDir: true,
    sourcemap: false,
    rollupOptions: {
      input: fileURLToPath(new URL('./index.html', import.meta.url)),
    },
  },
});
