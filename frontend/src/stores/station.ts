import { defineStore } from 'pinia'
import { ref } from 'vue'

export const names = { smoke: '极早期预警', current: '剩余电流监测' } as const
export type ModuleCode = keyof typeof names
export type Snapshot = {
  platform: 'windows' | 'kylin'
  state: 'INITIALIZING' | 'CONFIG_INVALID' | 'DATABASE_UNAVAILABLE' | 'UNCONFIGURED'
  message: string
  modules: ModuleCode[]
}

export function visibleModules(site: Snapshot | null) {
  if (site?.state !== 'UNCONFIGURED') return []
  return (Object.keys(names) as ModuleCode[]).filter(code => site.modules.includes(code))
}

export const useStation = defineStore('station', () => {
  const site = ref<Snapshot | null>(null)
  const loading = ref(false)
  const failed = ref(false)

  async function refresh() {
    if (loading.value) return
    loading.value = true
    failed.value = false
    site.value = null
    try {
      const res = await fetch('/api/v1/station', { cache: 'no-store' })
      if (!res.ok) throw new Error('HTTP ' + res.status)
      const data = await res.json()
      if (!Array.isArray(data?.modules) || !data.message || !data.state) {
        throw new Error('站点响应不完整')
      }
      site.value = data
    } catch (error) {
      failed.value = true
      console.error('站点状态获取失败', error)
    } finally {
      loading.value = false
    }
  }
  return { site, loading, failed, refresh }
})
