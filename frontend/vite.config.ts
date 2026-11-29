/// <reference types="vitest/config" />
import tailwindcss from '@tailwindcss/vite';
import react from '@vitejs/plugin-react';
import { defineConfig, loadEnv, type ProxyOptions } from 'vite';

/**
 * The LogiPulse backend has no CORS support and its API-key filter rejects CORS preflight requests, so the
 * browser must reach the API on the same origin as the page. In development (and `vite preview`) this proxy
 * forwards the API paths to Spring Boot; in production a reverse proxy does the same job.
 * The proxy forwards requests unchanged (including the X-API-Key header) and does not log them.
 */
export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, process.cwd(), 'VITE_');
  const target = env.VITE_DEV_PROXY_TARGET || 'http://localhost:8080';
  const proxy: Record<string, ProxyOptions> = {
    '/v1': { target, changeOrigin: true },
    '/actuator/health': { target, changeOrigin: true },
  };

  return {
    plugins: [react(), tailwindcss()],
    server: { port: 5173, strictPort: true, proxy },
    preview: { port: 4173, strictPort: true, proxy },
    build: { sourcemap: true },
    test: {
      environment: 'jsdom',
      setupFiles: ['./src/test/setup.ts'],
      include: ['src/**/*.test.{ts,tsx}'],
      restoreMocks: true,
    },
  };
});
