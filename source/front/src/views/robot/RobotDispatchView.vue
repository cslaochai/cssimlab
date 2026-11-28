<template>
  <div class="space-y-3">
    <!-- 运行状态 -->
    <el-card>
      <div class="flex flex-wrap items-center justify-between gap-3">
        <div>
          <h2 class="m-0 text-base font-semibold text-slate-800">物流机器人调度 · 需求发生器与车队</h2>
          <div class="mt-1 flex items-center gap-2 text-sm text-slate-500">
            <span
                class="inline-block h-2.5 w-2.5 rounded-full"
                :class="status?.running ? 'bg-emerald-500' : 'bg-slate-400'"
            />
            <span>{{ status?.running ? '补单中' : '发生器未启动' }}</span>
            <span v-if="status?.running">· 已运行 {{ uptimeText }}</span>
            <span>· 在途 {{ status?.inFlight ?? '—' }} / 车队 {{ status?.fleetSize ?? '—' }} 台</span>
          </div>
        </div>
      </div>
      <div class="mt-3 flex flex-wrap items-center gap-2">
        <el-tag v-for="tag in configTags" :key="tag" size="small" type="info" effect="plain">{{ tag }}</el-tag>
      </div>
    </el-card>

    <!-- KPI 卡片 -->
    <div class="grid grid-cols-2 gap-3 md:grid-cols-3 xl:grid-cols-6">
      <div class="stat-card">
        <div class="stat-k">在途单</div>
        <div class="stat-v">{{ metrics?.inFlight ?? '—' }}</div>
        <div class="stat-f">车队 {{ metrics?.fleetSize ?? '—' }} 台</div>
      </div>
      <div class="stat-card">
        <div class="stat-k">已签收</div>
        <div class="stat-v text-ok">{{ metrics?.completed ?? '—' }}</div>
        <div class="stat-f">完成率 {{ completionRate }}</div>
      </div>
      <div class="stat-card">
        <div class="stat-k">平均配送时长</div>
        <div class="stat-v">{{ fmtSec(metrics?.avgTotalSec) }}</div>
        <div class="stat-f">中位 {{ fmtSec(metrics?.medianTotalSec) }}</div>
      </div>
      <div class="stat-card">
        <div class="stat-k">平均电梯排队</div>
        <div class="stat-v">{{ fmtSec(metrics?.avgQueueSec) }}</div>
        <div class="stat-f">乘梯 {{ fmtSec(metrics?.avgRideSec) }}</div>
      </div>
      <div class="stat-card">
        <div class="stat-k">累计里程</div>
        <div class="stat-v">{{ Math.round(metrics?.totalOdometerM || 0) }} m</div>
        <div class="stat-f">单均 {{ Math.round(metrics?.avgOdometerM || 0) }} m</div>
      </div>
      <div class="stat-card">
        <div class="stat-k">急送占比</div>
        <div class="stat-v">{{ metrics?.urgentRatio ?? 0 }}%</div>
        <div class="stat-f">取消 {{ metrics?.cancelled ?? 0 }} / 异常 {{ metrics?.abnormal ?? 0 }}</div>
      </div>
    </div>

    <!-- 状态分布 -->
    <div class="flex flex-wrap items-center gap-x-4 gap-y-1 text-sm text-slate-500">
      <span v-for="(count, label) in metrics?.statusCounts || {}" :key="label">
        {{ label }} <b class="font-semibold text-slate-700">{{ count }}</b>
      </span>
      <span v-if="metrics?.error" class="text-bad">{{ metrics.error }}</span>
    </div>

    <!-- 车队实时网格 -->
    <el-card header="车队实时状态">
      <div v-if="fleet.length" class="grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-3 xl:grid-cols-5">
        <div v-for="robot in fleet" :key="robot.deviceId" class="robot-card" :class="{ alarm: rawState(robot) === 'ALARM' }">
          <div class="robot-head">
            <span class="robot-id">{{ robot.deviceId }}</span>
            <el-tag :type="stateTagType(rawState(robot))" size="small">{{ stateLabel(rawState(robot)) }}</el-tag>
            <span class="ml-auto" :class="batteryClass(robot.battery ?? robot.metrics?.battery)">
              电量 {{ robot.battery ?? robot.metrics?.battery ?? '—' }}%
            </span>
          </div>
          <div class="robot-meta">
            <div><div class="meta-k">位置</div><div>{{ robot.metrics?.location || '—' }}</div></div>
            <div>
              <div class="meta-k">载重</div>
              <div>{{ Number(robot.metrics?.loadKg || 0).toFixed(1) }} kg · 箱 {{ robot.metrics?.boxesOnboard ?? 0 }}/{{ robot.metrics?.boxCount ?? 0 }}</div>
            </div>
            <div><div class="meta-k">里程</div><div>{{ Math.round(robot.metrics?.odometerM || 0) }} m</div></div>
            <div><div class="meta-k">任务优先级</div><div>{{ robot.metrics?.priority || '—' }}</div></div>
          </div>
        </div>
      </div>
      <el-empty v-else description="暂无机器人数据" :image-size="60" />
    </el-card>

    <!-- 单据与按车效率 -->
    <div class="grid grid-cols-1 gap-3 xl:grid-cols-3">
      <el-card class="xl:col-span-2" header="最近配送单">
        <el-table :data="recentOrders" size="small" empty-text="暂无单据" height="360">
          <el-table-column label="单号" width="100">
            <template #default="{ row }">{{ shortOrderNo(row.orderNo) }}</template>
          </el-table-column>
          <el-table-column prop="sourceDeptName" label="站点" min-width="110" show-overflow-tooltip />
          <el-table-column prop="goodsName" label="货物" min-width="160" show-overflow-tooltip />
          <el-table-column label="路线" min-width="150">
            <template #default="{ row }">{{ row.fromStation }} → {{ row.toStation }}</template>
          </el-table-column>
          <el-table-column prop="priorityLabel" label="优先级" width="80" />
          <el-table-column label="状态" width="90">
            <template #default="{ row }">
              <el-tag :type="orderTagType(row.statusLabel)" size="small">{{ row.statusLabel }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column prop="robotNo" label="车辆" width="90" />
          <el-table-column label="时长" width="90" align="right">
            <template #default="{ row }">{{ fmtSec(row.totalSec) }}</template>
          </el-table-column>
        </el-table>
      </el-card>

      <el-card header="按车完成效率">
        <el-table :data="byRobot" size="small" empty-text="暂无已完成单据" height="360">
          <el-table-column prop="robotNo" label="车辆" width="100" />
          <el-table-column prop="completed" label="完成" width="70" align="right" />
          <el-table-column label="均时长" width="90" align="right">
            <template #default="{ row }">{{ fmtSec(row.avgTotalSec) }}</template>
          </el-table-column>
          <el-table-column label="均排队" width="90" align="right">
            <template #default="{ row }">{{ fmtSec(row.avgQueueSec) }}</template>
          </el-table-column>
          <el-table-column label="里程" align="right">
            <template #default="{ row }">{{ Math.round(row.totalOdometerM || 0) }} m</template>
          </el-table-column>
        </el-table>
      </el-card>
    </div>
  </div>
</template>

<script setup>
import { computed, onMounted, onUnmounted, ref } from 'vue'
import {
  getRobotStatus,
  getRobotMetrics,
  getDeviceList,
} from '@/api/simlab'
import {
  robotStateLabel,
  stateTagType,
  orderTagType,
  batteryClass,
  fmtSec,
  fmtUptime,
  shortOrderNo,
} from '@/lib/simlab'

const status = ref(null)
const metrics = ref(null)
const fleet = ref([])
let pollTimer = null

const rawState = (robot) => robot?.metrics?.state || robot?.state || ''
const stateLabel = (s) => robotStateLabel(s)

const uptimeText = computed(() => fmtUptime(status.value?.uptimeSec))

const completionRate = computed(() => {
  const total = metrics.value?.total
  if (!total) return '—'
  return `${Math.round((metrics.value.completed * 100) / total)}%`
})

const configTags = computed(() => {
  const c = status.value?.config || {}
  const g = status.value?.metrics || {}
  return [
    `间隔 ${c.intervalSeconds || '—'} 秒`,
    `积压水位 ×${c.backlogRatio ?? '—'}`,
    `夜间急送比例 ${Math.round((c.nightUrgentRatio || 0) * 100)}%`,
    `线路 ${c.trips ?? '—'} 条`,
    `已建单 ${g.created ?? 0}`,
    `建单失败 ${g.failed ?? 0}`,
    `积压跳过 ${g.skippedBacklog ?? 0}`,
  ]
})

const recentOrders = computed(() => metrics.value?.recentOrders || [])
const byRobot = computed(() => metrics.value?.byRobot || [])

async function fetchAll() {
  const [s, m, f] = await Promise.allSettled([
    getRobotStatus(),
    getRobotMetrics(),
    getDeviceList('robot'),
  ])
  if (s.status === 'fulfilled') status.value = s.value.data
  if (m.status === 'fulfilled') metrics.value = m.value.data
  if (f.status === 'fulfilled') fleet.value = f.value.data || []
}

onMounted(() => {
  fetchAll()
  pollTimer = setInterval(fetchAll, 2000)
})

onUnmounted(() => {
  clearInterval(pollTimer)
})
</script>
