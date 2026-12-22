import type { ProxyOptions } from 'vite';

export declare const DEFAULT_BACKEND_TARGET: string;
export declare function createBackendProxy(target?: string): Record<string, ProxyOptions>;
