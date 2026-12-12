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
    // 升版本时必须同步改这里，避免把产物写进上一个版本目录；.gitignore 已通配 xdr-release-v*/
    outDir: '../xdr-release-v2.12.0/frontend',
    // 静态资源目录默认叫 assets，会和资产列表页的 SPA 路由 /assets 撞名：
    // 刷新 /assets 时 nginx 命中真实目录且没有 index.html，直接 403 白屏。
    // 改成 static 从根上避开，nginx 也就不需要为 /assets 写特殊规则了。
    assetsDir: 'static',
    emptyOutDir: true,
  },
})
