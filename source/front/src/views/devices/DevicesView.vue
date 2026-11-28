<template>
  <div class="space-y-3">
    <div class="page-head">
      <div>
        <h2>设备遥测总览</h2>
        <div class="page-sub">监护仪、输液泵、物流机器人、环境与冷链等设备的实时状态、电量与指标快照，5 秒自动刷新</div>
      </div>
    </div>

    <!-- 筛选 -->
    <el-card>
      <div class="flex flex-wrap items-center gap-3">
        <el-select v-model="filterType" placeholder="全部类型" clearable style="width: 160px">
          <el-option v-for="(label, code) in DEVICE_TYPE_LABEL" :key="code" :label="label" :value="code" />
        </el-select>
        <el-input v-model="keyword" placeholder="搜索设备编号" clearable style="width: 200px" />
      </div>
    </el-card>

    <!-- KPI -->
    <div class="grid grid-cols-2 gap-3 md:grid-cols-5">
      <div class="stat-card">
        <div class="stat-k">设备总数</div>
        <div class="stat-v">{{ devices.length }}</div>
      </div>
      <div class="stat-card">
        <div class="stat-k">运行中</div>
        <div class="stat-v text-ok">{{ runningCount }}</div>
      </div>
      <div class="stat-card">
        <div class="stat-k">告警</div>
        <div class="stat-v text-bad">{{ alarmCount }}</div>
      </div>
      <div class="stat-card">
        <div class="stat-k">低电量</div>
        <div class="stat-v text-warn">{{ lowBatteryCount }}</div>
      </div>
      <div class="stat-card">
        <div class="stat-k">电池款</div>
        <div class="stat-v">{{ batteryList.length }}</div>
      </div>
    </div>

    <!-- 设备卡片 -->
    <div class="grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-3 xl:grid-cols-4">
      <div v-for="d in filteredDevices" :key="d.deviceId" class="robot-card" :class="{ alarm: d.state === 'ALARM' || d.state === 'FAULT' }">
        <div class="robot-head">
          <span class="robot-id">{{ d.deviceId }}</span>
          <el-tag size="small" effect="plain">{{ typeLabel(d.deviceType) }}</el-tag>
          <el-tag :type="stateTag(d.state)" size="small">{{ d.state || '—' }}</el-tag>
        </div>
        <div class="robot-meta">
          <div>
            <div class="meta-k">供电</div>
            <div>{{ d.powerTypeLabel || d.powerType || '—' }}</div>
          </div>
          <div>
            <div class="meta-k">电量</div>
            <div v-if="d.battery != null" :class="batteryClass(d.battery)">{{ d.battery }}%</div>
            <div v-else>—</div>
          </div>
        </div>
        <div class="kv-grid mt-2" style="grid-template-columns: repeat(2, 1fr)">
          <div v-for="entry in metricEntries(d.metrics)" :key="entry.k">
            <div class="kv-k">{{ entry.k }}</div>
            <div class="kv-v">{{ entry.v }}</div>
          </div>
        </div>
        <div class="mt-2 border-t border-slate-100 pt-2 text-xs text-slate-400">
          上报 {{ d.lastReport || '—' }}
        </div>
      </div>
    </div>
    <el-empty v-if="!filteredDevices.length" description="暂无设备快照" />

    <!-- 电池台账 -->
    <el-card header="电池款台账">
      <el-table :data="batteryList" size="small" empty-text="暂无电池款设备" height="300">
        <el-table-column prop="deviceId" label="设备编号" width="150" />
        <el-table-column label="类型" width="110">
          <template #default="{ row }">{{ typeLabel(row.deviceType) }}</template>
        </el-table-column>
        <el-table-column prop="powerTypeLabel" label="供电方式" width="130" />
        <el-table-column label="电量" width="100">
          <template #default="{ row }">
            <span :class="batteryClass(row.battery)">{{ row.battery }}%</span>
          </template>
        </el-table-column>
        <el-table-column prop="state" label="状态" width="100" />
        <el-table-column label="可换电" width="90">
          <template #default="{ row }">
            <el-tag :type="row.replaceable ? 'success' : 'info'" size="small">{{ row.replaceable ? '可换' : '不可换' }}</el-tag>
          </template>
        </el-table-column>
      </el-table>
    </el-card>
  </div>
</template>

<script setup>
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { getDeviceList, getBatteryDevices } from '@/api/simlab'
import { DEVICE_TYPE_LABEL, batteryClass } from '@/lib/simlab'

const devices = ref([])
const batteryList = ref([])
const filterType = ref('')
const keyword = ref('')
let pollTimer = null

const typeLabel = (code) => DEVICE_TYPE_LABEL[code] || code || '—'

function stateTag(s) {
  if (s === 'ALARM' || s === 'FAULT') return 'danger'
  if (s === 'OFFLINE') return 'info'
  if (s === 'IDLE') return 'success'
  return 'primary'
}

function metricEntries(metrics) {
  const map = metrics || {}
  return Object.entries(map).map(([k, v]) => ({
    k,
    v: v == null ? '—' : typeof v === 'number' ? (Number.isInteger(v) ? v : v.toFixed(1)) : String(v),
  }))
}

const filteredDevices = computed(() => {
  const kw = keyword.value.trim().toLowerCase()
  return devices.value.filter((d) => {
    if (filterType.value && d.deviceType !== filterType.value) return false
    if (kw && !String(d.deviceId || '').toLowerCase().includes(kw)) return false
    return true
  })
})

const runningCount = computed(() => devices.value.filter((d) => !['IDLE', 'OFFLINE', 'ALARM', 'FAULT'].includes(d.state)).length)
const alarmCount = computed(() => devices.value.filter((d) => d.state === 'ALARM' || d.state === 'FAULT').length)
const lowBatteryCount = computed(() => devices.value.filter((d) => d.battery != null && d.battery < 30).length)

async function fetchAll() {
  const [list, bat] = await Promise.allSettled([getDeviceList(), getBatteryDevices()])
  if (list.status === 'fulfilled') devices.value = list.value.data || []
  if (bat.status === 'fulfilled') batteryList.value = bat.value.data || []
}

onMounted(() => {
  fetchAll()
  pollTimer = setInterval(fetchAll, 5000)
})

onUnmounted(() => clearInterval(pollTimer))
</script>
