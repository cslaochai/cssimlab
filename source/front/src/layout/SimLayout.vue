<template>
  <div class="min-h-screen bg-slate-50">
    <header class="sim-header sticky top-0 z-30 flex h-16 items-center justify-between px-6">
      <div class="flex items-center gap-3">
        <div class="flex h-9 w-9 items-center justify-center rounded-full bg-white/15">
          <Cpu class="h-5 w-5 text-white" />
        </div>
        <div class="flex flex-col">
          <span class="text-[18px] font-semibold tracking-wide text-white">SimLab 仿真实验室</span>
          <span class="text-xs text-white/70">业务链路与设备遥测仿真 · 调度算法沙箱</span>
        </div>
      </div>
      <div class="flex items-center gap-4 text-sm text-white">
        <div class="flex items-center gap-2">
          <span
            class="inline-block h-2.5 w-2.5 rounded-full"
            :class="backendOnline ? 'bg-emerald-400' : 'bg-slate-400'"
          />
          <span>{{ backendOnline ? '仿真后端已连接' : '仿真后端未连接' }}</span>
        </div>
        <div class="h-6 w-px bg-white/30" />
        <span class="font-mono">{{ currentTime }}</span>
      </div>
    </header>

    <div class="flex" style="height: calc(100vh - var(--sim-header-h))">
      <aside class="sim-sidebar flex w-64 shrink-0 flex-col border-r border-white/10 text-white">
        <nav class="flex-1 overflow-y-auto px-2 py-3">
          <div v-for="group in navGroups" :key="group.title" class="mb-4">
            <div class="px-3 pb-1.5 text-[11px] font-medium tracking-wider text-white/45">
              {{ group.title }}
            </div>
            <router-link
              v-for="item in group.items"
              :key="item.path"
              :to="item.path"
              :end="item.end"
              class="sidebar-item relative flex items-center gap-3 rounded-lg px-3 py-2.5 text-[13px] font-normal text-slate-200 hover:bg-white/10 hover:text-white"
              active-class="sidebar-active bg-white/[0.16] text-white"
            >
              <component :is="resolveIcon(item.icon)" class="h-[18px] w-[18px] shrink-0" />
              <span>{{ item.label }}</span>
            </router-link>
          </div>
        </nav>
        <div class="shrink-0 border-t border-white/20 p-3 text-xs text-white/50">
          仿真数据仅用于开发联调与演示，不接生产环境
        </div>
      </aside>

      <div class="flex-1 overflow-auto">
        <main class="p-3">
          <router-view />
        </main>
      </div>
    </div>
  </div>
</template>

<script setup>
import { onMounted, onUnmounted, ref, resolveComponent } from 'vue'
import { Cpu } from '@element-plus/icons-vue'
import { getEngineStatus } from '@/api/simlab'

const backendOnline = ref(false)
const currentTime = ref('')
let clockTimer = null
let probeTimer = null

const navGroups = [
  {
    title: '总览',
    items: [{ path: '/', label: '驾驶舱', icon: 'Odometer', end: true }],
  },
  {
    title: '业务链路',
    items: [
      { path: '/journey', label: '门诊链路', icon: 'FirstAidKit' },
      { path: '/emergency', label: '急诊动线', icon: 'AlarmClock' },
      { path: '/infusion', label: '输液室', icon: 'Droplet' },
      { path: '/robot', label: '机器人调度', icon: 'Van' },
    ],
  },
  {
    title: '影像设备',
    items: [
      { path: '/imaging', label: 'CT / MRI / DR / 超声', icon: 'Picture' },
      { path: '/imaging-journey', label: '影像链路八时点', icon: 'Connection' },
    ],
  },
  {
    title: '设备仿真',
    items: [{ path: '/devices', label: '设备遥测总览', icon: 'Cpu' }],
  },
  {
    title: '留痕追溯',
    items: [{ path: '/trace', label: '链路追溯', icon: 'Document' }],
  },
]

function resolveIcon(name) {
  return resolveComponent(name)
}

const dayNames = ['周日', '周一', '周二', '周三', '周四', '周五', '周六']

function updateClock() {
  const now = new Date()
  const h = String(now.getHours()).padStart(2, '0')
  const m = String(now.getMinutes()).padStart(2, '0')
  const s = String(now.getSeconds()).padStart(2, '0')
  currentTime.value = `${now.getFullYear()}-${String(now.getMonth() + 1).padStart(2, '0')}-${String(now.getDate()).padStart(2, '0')} ${h}:${m}:${s} ${dayNames[now.getDay()]}`
}

async function probeBackend() {
  try {
    await getEngineStatus()
    backendOnline.value = true
  } catch {
    backendOnline.value = false
  }
}

onMounted(() => {
  updateClock()
  clockTimer = setInterval(updateClock, 1000)
  probeBackend()
  probeTimer = setInterval(probeBackend, 5000)
})

onUnmounted(() => {
  clearInterval(clockTimer)
  clearInterval(probeTimer)
})
</script>

<style scoped>
.sidebar-active::before {
  content: '';
  position: absolute;
  left: 0;
  top: 50%;
  transform: translateY(-50%);
  width: 3px;
  height: 60%;
  border-radius: 0 3px 3px 0;
  background: #fff;
}
</style>
