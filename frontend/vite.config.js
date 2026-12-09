import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

// SINGLE_BUNDLE=1 时打成单文件，供受限网络（如临时隧道）部署，jar 内嵌也用它；
// 默认保留路由级拆包，生产环境可缓存、按需加载。
// 关键：两种模式输出到不同目录，避免普通 build 覆盖单包产物后 jar 里 app.js 404。
const single = process.env.SINGLE_BUNDLE === '1'

export default defineConfig({
  plugins: [vue()],
  base: '/',
  server: {
    port: 5173,
    strictPort: true,
    host: '0.0.0.0',
    proxy: { '/api': { target: 'http://127.0.0.1:8090', changeOrigin: true } }
  },
  build: {
    outDir: single ? 'dist-single' : 'dist',
    emptyOutDir: true,
    chunkSizeWarningLimit: 1500,
    ...(single && {
      cssCodeSplit: false,
      assetsInlineLimit: 1024 * 1024,
      rollupOptions: {
        output: {
          inlineDynamicImports: true,
          entryFileNames: 'app.js',
          assetFileNames: 'app.[ext]'
        }
      }
    })
  }
})