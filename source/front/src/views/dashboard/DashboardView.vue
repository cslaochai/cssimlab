<template>
  <div class="space-y-3">
    <div class="page-head">
      <div>
        <h2>仿真驾驶舱</h2>
        <div class="page-sub">门诊链路、输液室、机器人调度与设备遥测的统一运行快照，5 秒自动刷新</div>
      </div>
    </div>

    <!-- 顶层 KPI -->
    <div class="grid grid-cols-2 gap-3 md:grid-cols-4">
      <div class="stat-card">
        <div class="stat-k">接入设备</div>
        <div class="stat-v">{{ engine?.deviceCount ?? '—' }}</div>
        <div class="stat-f">{{ stateSummary }}</div>
      </div>
      <div class="stat-card">
        <div class="stat-k">门诊全程完成</div>
        <div class="stat-v text-ok">{{ funnel['全程完成'] ?? 0 }}</div>
        <div class="stat-f">挂号 {{ funnel['挂号'] ?? 0 }} · 接诊 {{ funnel['接诊'] ?? 0 }}</div>
      </div>
      <div class="stat-card">
        <div class="stat-k">输液在院</div>
        <div class="stat-v">{{ infusion?.activePatients ?? '—' }}</div>
        <div class="stat-f">座位 {{ infusion?.room?.occupied ?? 0 }} 占用 / {{ infusion?.room?.free ?? 0 }} 空闲</div>
      </div>
      <div class="stat-card">
        <div class="stat-k">机器人在途单</div>
        <div class="stat-v">{{ robot?.inFlight ?? '—' }}</div>
        <div class="stat-f">车队 {{ robot?.fleetSize ?? '—' }} 台</div>
      </div>
    </div>

    <!-- 各链路状态卡 -->
    <div class="grid grid-cols-1 gap-3 lg:grid-cols-3">
      <div class="chain-card">
        <div class="chain-head">
          <span class="dot" :class="journey?.running ? 'dot-run' : 'dot-stop'" />
          <span class="chain-title">门诊链路</span>
          <router-link class="chain-link" to="/journey">进入链路 →</router-link>
        </div>
        <div class="metric-inline">
          <span>状态 <b>{{ journey?.running ? '运行中' : '未启动' }}</b></span>
          <span>模式 <b>{{ journey?.mode || '—' }}</b></span>
          <span>运行 <b>{{ fmtUptime(journey?.uptimeSec) }}</b></span>
        </div>
        <div class="metric-inline mt-2">
          <span>发起 <b>{{ funnel['发起'] ?? 0 }}</b></span>
          <span>结算 <b>{{ funnel['结算'] ?? 0 }}</b></span>
          <span>业务异常 <b class="text-bad">{{ journey?.metrics?.bizError ?? 0 }}</b></span>
          <span>HTTP 异常 <b class="text-bad">{{ journey?.metrics?.httpError ?? 0 }}</b></span>
        </div>
      </div>

      <div class="chain-card">
        <div class="chain-head">
          <span class="dot" :class="infusion?.running ? 'dot-run' : 'dot-stop'" />
          <span class="chain-title">输液室</span>
          <router-link class="chain-link" to="/infusion">进入输液室 →</router-link>
        </div>
        <div class="metric-inline">
          <span>状态 <b>{{ infusion?.running ? '运行中' : '未启动' }}</b></span>
          <span>在院 <b>{{ infusion?.activePatients ?? 0 }}</b></span>
          <span>运行 <b>{{ fmtUptime(infusion?.uptimeSec) }}</b></span>
        </div>
        <div class="metric-inline mt-2">
          <span>已完成 <b>{{ infusion?.metrics?.completed ?? 0 }}</b></span>
          <span>皮试阳性 <b>{{ infusion?.metrics?.skinPositive ?? 0 }}</b></span>
          <span>中止 <b class="text-bad">{{ infusion?.metrics?.aborted ?? 0 }}</b></span>
          <span>失败 <b class="text-bad">{{ infusion?.metrics?.failures ?? 0 }}</b></span>
        </div>
      </div>

      <div class="chain-card">
        <div class="chain-head">
          <span class="dot" :class="robot?.running ? 'dot-run' : 'dot-stop'" />
          <span class="chain-title">机器人调度</span>
          <router-link class="chain-link" to="/robot">进入调度 →</router-link>
        </div>
        <div class="metric-inline">
          <span>状态 <b>{{ robot?.running ? '补单中' : '未启动' }}</b></span>
          <span>在途 <b>{{ robot?.inFlight ?? 0 }}</b></span>
          <span>车队 <b>{{ robot?.fleetSize ?? 0 }}</b></span>
        </div>
        <div class="metric-inline mt-2">
          <span>已建单 <b>{{ robot?.metrics?.created ?? 0 }}</b></span>
          <span>建单失败 <b class="text-bad">{{ robot?.metrics?.failed ?? 0 }}</b></span>
          <span>积压跳过 <b>{{ robot?.metrics?.skippedBacklog ?? 0 }}</b></span>
        </div>
      </div>
    </div>

    <div class="grid grid-cols-1 gap-3 xl:grid-cols-3">
      <!-- 设备类型分布 -->
      <el-card header="设备类型分布">
        <div v-if="typeRows.length" class="space-y-2">
          <div v-for="row in typeRows" :key="row.type" class="funnel-row">
            <span class="funnel-label">{{ row.label }}</span>
            <div class="funnel-bar">
              <div class="funnel-fill" :style="{ width: row.pct + '%' }" />
            </div>
            <span class="funnel-val">{{ row.count }}</span>
          </div>
        </div>
        <el-empty v-else description="暂无设备数据" :image-size="60" />
      </el-card>

      <!-- 设备状态分布 -->
      <el-card header="设备状态分布">
        <div v-if="stateRows.length" class="kv-grid">
          <div v-for="row in stateRows" :key="row.key">
            <div class="kv-k">{{ row.key }}</div>
            <div class="kv-v">{{ row.count }}</div>
          </div>
        </div>
        <el-empty v-else description="暂无设备数据" :image-size="60" />
      </el-card>

      <!-- 最近失败 -->
      <el-card header="门诊链路最近失败">
        <el-table :data="failures" size="small" empty-text="暂无失败记录" height="240">
          <el-table-column prop="time" label="时间" width="88" />
          <el-table-column prop="step" label="环节" width="110" show-overflow-tooltip />
          <el-table-column prop="reason" label="原因" show-overflow-tooltip />
        </el-table>
      </el-card>
    </div>
  </div>
</template>

<script setup>
import { computed, onMounted, onUnmounted, ref } from 'vue'
import {
  getEngineStatus,
  getJourneyStatus,
  getInfusionStatus,
  getRobotStatus,
} from '@/api/simlab'
import { DEVICE_TYPE_LABEL, fmtUptime } from '@/lib/simlab'

const engine = ref(null)
const journey = ref(null)
const infusion = ref(null)
const robot = ref(null)
let pollTimer = null

const funnel = computed(() => journey.value?.funnel || {})
const failures = computed(() => journey.value?.recentFailures || [])

const stateSummary = computed(() => {
  const by = engine.value?.byState || {}
  const parts = Object.entries(by).map(([k, v]) => `${k} ${v}`)
  return parts.length ? parts.join(' · ') : '状态未知'
})

const typeRows = computed(() => {
  const by = engine.value?.byType || {}
  const entries = Object.entries(by)
  const max = Math.max(1, ...entries.map(([, v]) => Number(v) || 0))
  return entries.map(([type, count]) => ({
    type,
    label: DEVICE_TYPE_LABEL[type] || type,
    count: Number(count) || 0,
    pct: Math.round(((Number(count) || 0) / max) * 100),
  }))
})

const stateRows = computed(() =>
  Object.entries(engine.value?.byState || {}).map(([key, count]) => ({ key, count: Number(count) || 0 })),
)

async function fetchAll() {
  const [e, j, i, r] = await Promise.allSettled([
    getEngineStatus(),
    getJourneyStatus(),
    getInfusionStatus(),
    getRobotStatus(),
  ])
  if (e.status === 'fulfilled') engine.value = e.value.data
  if (j.status === 'fulfilled') journey.value = j.value.data
  if (i.status === 'fulfilled') infusion.value = i.value.data
  if (r.status === 'fulfilled') robot.value = r.value.data
}

onMounted(() => {
  fetchAll()
  pollTimer = setInterval(fetchAll, 5000)
})

onUnmounted(() => clearInterval(pollTimer))
</script>
