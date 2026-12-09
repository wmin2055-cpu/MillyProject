import { createPinia } from 'pinia'

/** 单独导出 pinia 实例：router 守卫里需要用到 store，必须在 install 之前可引用 */
const pinia = createPinia()

export default pinia
