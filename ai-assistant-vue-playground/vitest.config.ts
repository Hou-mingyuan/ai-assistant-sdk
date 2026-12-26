import { fileURLToPath, URL } from 'node:url'
import { defineConfig } from 'vitest/config'
import vue from '@vitejs/plugin-vue'

export default defineConfig({
  plugins: [vue()],
  resolve: {
    alias: {
      '@': fileURLToPath(new URL('./src', import.meta.url)),
    },
  },
  test: {
    environment: 'jsdom',
    // Let Vite transform the lazy view's stylesheet instead of handing CSS to Node.
    server: { deps: { inline: ['@ai-assistant/vue'] } },
    globals: false,
    setupFiles: ['./src/test/setup.ts'],
  },
})
