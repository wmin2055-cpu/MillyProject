import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

// SINGLE_BUNDLE=1 时打成单文件，供受限网络（如临时隧道）部署；
// 默认保留路由级拆包，生产环境可缓存、按需加载。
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
    outDir: 'dist',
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