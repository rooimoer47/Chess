/// <reference types="vitest/config" />
import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';

export default defineConfig({
  plugins: [react()],
  server: {
    proxy: {
      '/ws': {
        target: 'ws://localhost:8080',
        ws: true,
      },
      '/api': {
        target: 'http://localhost:8080',
      },
    },
  },
  test: {
    // e2e/*.spec.ts are Playwright tests
    include: ['src/**/*.test.ts'],
  },
  build: {
    // Production build output goes into Spring Boot's static resources
    outDir: '../src/main/resources/static',
    emptyOutDir: true,
  },
});
