import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'
import { resolve } from 'path'

export default defineConfig({
  plugins: [vue()],
  resolve: {
    alias: {
      '@': resolve(__dirname, 'src'),
    },
  },
  server: {
    port: 5173,
    proxy: {
      '/api': {
        target: 'http://localhost:8000',
        changeOrigin: true,
      },
    },
  },
  build: {
    // 构建产物直接输出到当前版本发布目录（约定：一次发布一个 xdr-release-vX.Y.Z 目录）
    // 升版本时必须同步改这里 + .gitignore，避免把产物写进上一个版本目录
    outDir: '../xdr-release-v2.3.0/frontend',
    emptyOutDir: true,
  },
})
