<template>
  <div class="space-y-3">
    <div class="page-head">
      <div>
        <h2>影像设备</h2>
        <div class="page-sub">CT / MRI / DR / 超声的待机、预热、扫描进度与专属指标，5 秒自动刷新；只观察不下发操作</div>
      </div>
    </div>

    <!-- 筛选 -->
    <el-card>
      <div class="flex flex-wrap items-center gap-3">
        <el-select v-model="filterType" placeholder="全部类型" clearable style="width: 180px">
          <el-option
            v-for="(label, code) in IMAGING_TYPES"
            :key="code"
            :label="label"
            :value="code"
          />
        </el-select>
        <el-input v-model="keyword" placeholder="搜索设备编号 / 检查号" clearable style="width: 220px" />
      </div>
    </el-card>

    <!-- KPI -->
    <div class="grid grid-cols-2 gap-3 md:grid-cols-4">
      <div class="stat-card">
        <div class="stat-k">设备总数</div>
        <div class="stat-v">{{ devices.length }}</div>
      </div>
      <div class="stat-card">
        <div class="stat-k">扫描中</div>
        <div class="stat-v text-ok">{{ scanningCount }}</div>
      </div>
      <div class="stat-card">
        <div class="stat-k">待机 / 预热</div>
        <div class="stat-v">{{ idleCount }}</div>
      </div>
      <div class="stat-card">
        <div class="stat-k">累计完成检查</div>
        <div class="stat-v">{{ totalStudies }}</div>
      </div>
    </div>

    <!-- 设备卡片 -->
    <div class="grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-3">
      <div v-for="d in filteredDevices" :key="d.deviceId" class="robot-card"
           :class="{ alarm: d.state === 'ALARM' }">
        <div class="robot-head">
          <span class="robot-id">{{ d.deviceId }}</span>
          <el-tag size="small" effect="plain">{{ typeLabel(d.deviceType) }}</el-tag>
          <el-tag :type="stateTag(d.state)" size="small">{{ imagingStateLabel(d.state) }}</el-tag>
        </div>

        <div class="mt-2 flex items-center justify-between text-xs">
          <span class="text-slate-500">当前检查</span>
          <span class="font-mono text-slate-700">
            {{ d.metrics?.currentAccession || (d.metrics?.manualStudy ? '自由扫描' : '空闲') }}
          </span>
        </div>
        <div class="mb-1 flex items-center justify-between text-xs text-slate-400">
          <span>{{ d.metrics?.currentPatient || '—' }}</span>
          <span>排队 {{ d.metrics?.worklistSize ?? 0 }} 单</span>
        </div>

        <div class="mt-2">
          <div class="mb-1 flex items-center justify-between text-xs text-slate-500">
            <span>{{ d.metrics?.examRef || '—' }}</span>
            <span>{{ d.metrics?.progressPct ?? 0 }}%</span>
          </div>
          <el-progress
            :percentage="d.metrics?.progressPct ?? 0"
            :status="d.state === 'ALARM' ? 'exception' : null"
            :stroke-width="10"
          />
        </div>

        <div class="kv-grid mt-2" style="grid-template-columns: repeat(2, 1fr)">
          <div v-for="entry in metricEntries(d.metrics)" :key="entry.k">
            <div class="kv-k">{{ entry.k }}</div>
            <div class="kv-v">{{ entry.v }}</div>
          </div>
        </div>

        <div class="mt-2 border-t border-slate-100 pt-2 text-xs text-slate-400">
          {{ d.metrics?.room || '—' }} · 上报 {{ d.lastReport || '—' }}
        </div>
      </div>
    </div>
    <el-empty v-if="!filteredDevices.length" description="暂无影像设备快照" />
  </div>
</template>

<script setup>
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { getDeviceList } from '@/api/simlab'
import { DEVICE_TYPE_LABEL, imagingStateLabel } from '@/lib/simlab'

const IMAGING_TYPES = {
  ct: DEVICE_TYPE_LABEL.ct,
  mri: DEVICE_TYPE_LABEL.mri,
  dr: DEVICE_TYPE_LABEL.dr,
  ultrasound: DEVICE_TYPE_LABEL.ultrasound,
}

const devices = ref([])
const filterType = ref('')
const keyword = ref('')
let pollTimer = null

const typeLabel = (code) => DEVICE_TYPE_LABEL[code] || code || '—'

function stateTag(s) {
  if (s === 'ALARM') return 'danger'
  if (s === 'SCANNING' || s === 'PROCESSING') return 'primary'
  if (s === 'WARMING') return 'warning'
  return 'success'
}

function metricEntries(metrics) {
  const map = metrics || {}
  const omit = ['examRef', 'room', 'progressPct', 'studiesDone', 'imagesDone',
    'currentAccession', 'currentPatient', 'worklistSize', 'manualStudy']
  return Object.entries(map)
    .filter(([k]) => !omit.includes(k))
    .map(([k, v]) => ({
      k,
      v: v == null ? '—' : typeof v === 'number' ? (Number.isInteger(v) ? v : v.toFixed(1)) : String(v),
    }))
}

const filteredDevices = computed(() => {
  const kw = keyword.value.trim().toLowerCase()
  return devices.value.filter((d) => {
    if (filterType.value && d.deviceType !== filterType.value) return false
    if (kw && !String(d.deviceId || '').toLowerCase().includes(kw)
      && !String(d.metrics?.examRef || '').toLowerCase().includes(kw)) return false
    return true
  })
})

const scanningCount = computed(() =>
  devices.value.filter((d) => ['SCANNING', 'PROCESSING'].includes(d.state)).length)
const idleCount = computed(() =>
  devices.value.filter((d) => ['IDLE', 'WARMING'].includes(d.state)).length)
const totalStudies = computed(() =>
  devices.value.reduce((sum, d) => sum + Number(d.metrics?.studiesDone || 0), 0))

async function fetchAll() {
  const list = await getDeviceList()
  const all = list.data || []
  devices.value = all.filter((d) => IMAGING_TYPES[d.deviceType])
}

onMounted(() => {
  fetchAll()
  pollTimer = setInterval(fetchAll, 5000)
})

onUnmounted(() => clearInterval(pollTimer))
</script>
