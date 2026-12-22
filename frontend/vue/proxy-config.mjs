export const DEFAULT_BACKEND_TARGET = 'http://127.0.0.1:8080';

/**
 * @param {string} [target]
 * @returns {Record<string, import('vite').ProxyOptions>}
 */
export function createBackendProxy(
  target = process.env.RAG_API_TARGET || DEFAULT_BACKEND_TARGET,
) {
  /** @returns {import('vite').ProxyOptions} */
  const sseFriendlyProxy = () => ({
    target,
    changeOrigin: true,
    timeout: 0,
    proxyTimeout: 0,
    configure(proxy) {
      proxy.on('proxyRes', (proxyRes) => {
        const contentType = String(proxyRes.headers['content-type'] ?? '');
        if (contentType.includes('text/event-stream')) {
          proxyRes.headers['cache-control'] = 'no-cache, no-transform';
          proxyRes.headers['x-accel-buffering'] = 'no';
        }
      });
    },
  });

  return {
    '/api': sseFriendlyProxy(),
    '/actuator': {
      target,
      changeOrigin: true,
    },
    '/mcp': sseFriendlyProxy(),
  };
}
