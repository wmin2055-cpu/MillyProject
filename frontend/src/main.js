import { createApp } from 'vue'
import ElementPlus from 'element-plus'
import 'element-plus/dist/index.css'
import zhCn from 'element-plus/es/locale/lang/zh-cn'
import * as ElementPlusIconsVue from '@element-plus/icons-vue'
import pinia from './stores'
import { useAuthStore } from './stores/auth'
import { setUnauthorizedHandler } from './api'
import router from './router'
import App from './App.vue'
import './styles/global.css'

const app = createApp(App)
for (const [key, comp] of Object.entries(ElementPlusIconsVue)) {
  app.component(key, comp)
}
app.use(pinia)
app.use(router)
app.use(ElementPlus, { locale: zhCn })

// 任意接口返回 401：清本地用户 + 回登录页（保留来源路径便于登录后跳回）
setUnauthorizedHandler(() => {
  const auth = useAuthStore(pinia)
  auth.clear()
  const current = router.currentRoute.value
  if (current.name !== 'login') {
    router.replace({
      name: 'login',
      query: current.fullPath && current.fullPath !== '/' ? { redirect: current.fullPath } : {}
    })
  }
})

app.mount('#app')
