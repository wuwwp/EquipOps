import { fileURLToPath, URL } from 'node:url'
import { defineConfig, type Plugin } from 'vite'
import vue from '@vitejs/plugin-vue'

// Vant 图标字体自带内嵌 woff2 与阿里 CDN woff 回退；演示栈需离线自包含并满足
// CSP font-src 'self' data:，构建时移除外部回退地址，仅保留内嵌字体。
function stripExternalVantFontFallback(): Plugin {
  return {
    name: 'strip-external-vant-font-fallback',
    enforce: 'pre',
    transform(code, id) {
      const normalized = id.replace(/\\/g, '/')
      if (!normalized.includes('/vant/') || !normalized.endsWith('.css')) return null
      const next = code.replace(
        /,\s*url\((['"]?)(?:\/\/|https?:\/\/)at\.alicdn\.com[^)]*\)\s*format\((['"])woff\2\)/g,
        '',
      )
      return next === code ? null : { code: next, map: null }
    },
  }
}

export default defineConfig({
  plugins: [stripExternalVantFontFallback(), vue()],
  resolve: {
    alias: {
      '@': fileURLToPath(new URL('./src', import.meta.url)),
    },
  },
  server: {
    port: 5173,
    proxy: {
      '/api': {
        target: process.env.VITE_DEV_PROXY_TARGET || 'http://127.0.0.1:8080',
        changeOrigin: true,
      },
      '/ws': {
        target: process.env.VITE_DEV_PROXY_TARGET || 'http://127.0.0.1:8080',
        changeOrigin: true,
        ws: true,
      },
    },
  },
})