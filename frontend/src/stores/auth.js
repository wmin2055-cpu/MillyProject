import { defineStore } from 'pinia'
import { api } from '../api'

/**
 * 登录态与权限（技术方案 5.3 / 9.1）。
 *
 * 关键约束（M1-AC4）：前端按 permissions 渲染按钮，不做"点了再报错"的界面。
 * 会话是服务端 Cookie（HttpOnly），前端只缓存用户信息用于渲染，
 * 刷新页面时必须用 /auth/me 重新校验，不能凭本地缓存判定已登录。
 */
export const useAuthStore = defineStore('auth', {
  state: () => ({
    user: null,
    checked: false, // 是否已经向服务端确认过登录态
    loading: false
  }),

  getters: {
    isLoggedIn: s => !!s.user,
    permissions: s => s.user?.permissions || [],
    roleCode: s => s.user?.role || '',
    roleLabel: s => s.user?.roleLabel || '',
    displayName: s => s.user?.displayName || s.user?.username || ''
  },

  actions: {
    /** 按权限判定；权限字符串见后端 Role 枚举 */
    can(perm) {
      if (!perm) return true
      return this.permissions.includes(perm)
    },
    canAny(perms) {
      if (!perms || !perms.length) return true
      return perms.some(p => this.permissions.includes(p))
    },

    async login(username, password) {
      this.loading = true
      try {
        const u = await api.login(username, password)
        this.user = u
        this.checked = true
        return u
      } finally {
        this.loading = false
      }
    },

    /** 刷新页面时恢复权限；未登录返回 null（不抛错） */
    async fetchMe() {
      try {
        const u = await api.me({ silent: true })
        this.user = u
        return u
      } catch (e) {
        this.user = null
        return null
      } finally {
        this.checked = true
      }
    },

    async logout() {
      try {
        await api.logout()
      } catch (e) {
        /* 会话可能已失效，忽略 */
      } finally {
        this.user = null
      }
    },

    /** 401 时清除本地用户，避免继续渲染越权按钮 */
    clear() {
      this.user = null
    }
  }
})