import vue from '@vitejs/plugin-vue'
import tailwindcss from '@tailwindcss/vite'
import { defineConfig } from 'vite'
import { resolve } from 'path'

export default defineConfig({
  base: process.env.VITE_BASE || '/',
  plugins: [vue(), tailwindcss()],
  resolve: {
    alias: {
      '@': resolve(import.meta.dirname, 'src'),
    },
  },
  server: {
    port: 3200,
    host: true,
    strictPort: false,
    // 仿真后端 simlab-web（Spring Boot，端口 18082）；本地开发把 /api 透传过去。
    proxy: {
      '/api': {
        target: process.env.VITE_API_TARGET || 'http://localhost:18082',
        changeOrigin: true,
        rewrite: (path) => path,
      },
    },
  },
})
