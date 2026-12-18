<script setup lang="ts">
import { computed, onMounted } from 'vue'
import { useRoute } from 'vue-router'
import { ElButton } from 'element-plus'
import 'element-plus/es/components/base/style/css'
import 'element-plus/es/components/button/style/css'
import { useStation, names, visibleModules } from '../stores/station'

const station = useStation()
const route = useRoute()
const modules = computed(() => visibleModules(station.site))
const heading = computed(() => {
  if (!route.params.module) return '站点总览'
  const selected = modules.value.find(code => code === route.params.module)
  return selected ? names[selected] : '模块不可用'
})
const status = computed(() => {
  if (station.failed) return '无法连接监控服务'
  if (!station.site || station.site.state === 'INITIALIZING') return '正在读取启动状态'
  if (station.site.state === 'UNCONFIGURED') return '待配置设备'
  return '站点尚未就绪'
})
onMounted(station.refresh)
</script>

<template>
  <header>
    <svg width="32" height="32" viewBox="0 0 32 32" fill="none" stroke="#62ded0" stroke-width="2" aria-hidden="true">
      <path d="M16 2 29 8v9q-1 8-13 13Q4 25 3 17V8Z M6 16h6l3-7 3 13 3-6h5"/>
    </svg>
    极早期预警与剩余电流监测
  </header>
  <main>
    <nav aria-label="业务导航">
      <RouterLink to="/">站点总览</RouterLink>
      <RouterLink v-for="code in modules" :key="code" :to="'/' + code">{{ names[code] }}</RouterLink>
    </nav>
    <div class="title">
      <h1>{{ heading }}</h1>
      <ElButton :loading="station.loading" @click="station.refresh">刷新状态</ElButton>
    </div>
    <section aria-live="polite">
      <svg width="94" height="72" viewBox="0 0 94 72" stroke="#347682" stroke-width="2" fill="none" aria-hidden="true">
        <rect x="8" y="5" width="78" height="49" rx="5" fill="#ecf7f7"/>
        <path d="M19 31h16l6-12 10 23 6-11h18M47 54v12M30 66h34"/>
      </svg>
      <h2>{{ status }}</h2>
      <p v-if="station.failed">请检查后台服务，再刷新状态。</p>
      <p v-else-if="station.site?.state === 'UNCONFIGURED'">本站尚未接入设备，暂无有效监测数据。</p>
      <p v-else>{{ station.site?.message }}</p>
    </section>
    <footer>启动检查 · {{ station.site?.platform === 'windows' ? 'Windows' : station.site?.platform === 'kylin' ? '银河麒麟' : '平台待核对' }}</footer>
  </main>
</template>

<style scoped>
header, main { font-family: "Microsoft YaHei", "Noto Sans CJK SC", sans-serif }
header { display:flex; align-items:center; gap:14px; padding:18px 5%; background:#132e41; color:white; font-size:19px; font-weight:600 }
main { width:min(90%,1200px); margin:auto; color:#183243 }
nav, .title { display:flex; align-items:center; gap:26px; flex-wrap:wrap }
nav { border-bottom:1px solid #dae5eb }
a { text-decoration:none; padding:20px 0; color:#526978 }
.router-link-active { color:#006b68; border-bottom:3px solid }
.title { justify-content:space-between; margin:16px 0 }
h1 { font-size:24px }
section { text-align:center; padding:clamp(50px,13vh,160px) 20px; background:#f6fafb; border:1px solid #dae5eb; border-radius:10px }
h2 { font-size:22px; margin:24px 0 12px }
p, footer { color:#536877; line-height:1.7 }
footer { font-size:14px; padding:20px 0 }
</style>
