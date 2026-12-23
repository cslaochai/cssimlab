<template>
  <div class="space-y-3">
    <div class="page-head">
      <div>
        <h2>门诊链路仿真</h2>
        <div class="page-sub">挂号 → 签到 → 接诊 → 结算 → 发药 → 检验/检查 的全流程闭环回放</div>
      </div>
    </div>

    <!-- 运行状态 -->
    <el-card>
      <div class="flex flex-wrap items-center justify-between gap-3">
        <div>
          <div class="flex items-center gap-2 text-sm text-slate-600">
            <span class="dot" :class="status?.running ? 'dot-run' : 'dot-stop'" />
            <span>{{ status?.running ? '链路运行中' : '链路未启动' }}</span>
            <span v-if="status?.running">· 已运行 {{ fmtUptime(status?.uptimeSec) }}</span>
            <span>· 模式 <b>{{ modeLabel(status?.mode) }}</b></span>
            <span>· 号源 {{ status?.slots ?? '—' }}</span>
          </div>
          <div class="metric-inline mt-2">
            <span>节奏 <b>{{ status?.pace?.minSeconds }}-{{ status?.pace?.maxSeconds }} 秒</b></span>
            <span>门诊时段 <b>{{ status?.pace?.business || '—' }}</b></span>
          </div>
        </div>
      </div>
    </el-card>

    <!-- KPI -->
    <div class="grid grid-cols-2 gap-3 md:grid-cols-5">
      <div class="stat-card">
        <div class="stat-k">总发起</div>
        <div class="stat-v">{{ metrics?.total ?? '—' }}</div>
      </div>
      <div class="stat-card">
        <div class="stat-k">成功完成</div>
        <div class="stat-v text-ok">{{ metrics?.ok ?? '—' }}</div>
      </div>
      <div class="stat-card">
        <div class="stat-k">业务异常</div>
        <div class="stat-v text-bad">{{ metrics?.bizError ?? '—' }}</div>
      </div>
      <div class="stat-card">
        <div class="stat-k">HTTP 异常</div>
        <div class="stat-v text-warn">{{ metrics?.httpError ?? '—' }}</div>
      </div>
      <div class="stat-card">
        <div class="stat-k">TPS</div>
        <div class="stat-v">{{ metrics?.tps ?? '—' }}</div>
      </div>
    </div>

    <!-- 超时催办办理（只读：办理由仿真定时巡检自动完成，页面不暴露写按钮） -->
    <el-card>
      <div class="flex flex-wrap items-center justify-between gap-3">
        <div>
          <div class="flex items-center gap-2 text-sm text-slate-600">
            <span>超时催办办理</span>
            <span v-if="draftWatch?.skipped" class="text-slate-400">· {{ draftWatch.skipped }}</span>
          </div>
          <div class="metric-inline mt-2">
            <span>本轮待办 <b>{{ draftWatch?.scanned ?? '—' }}</b></span>
            <span>已办理 <b class="text-ok">{{ draftWatch?.handled ?? '—' }}</b></span>
            <span>未办成 <b :class="draftWatch?.failed ? 'text-bad' : ''">{{ draftWatch?.failed ?? '—' }}</b></span>
          </div>
        </div>
      </div>
      <el-table v-if="draftActions.length" :data="draftActions" size="small" class="mt-3" empty-text="本轮暂无办理动作">
        <el-table-column prop="kind" label="类型" width="90" />
        <el-table-column prop="patientName" label="患者" width="110" show-overflow-tooltip />
        <el-table-column prop="doctorName" label="办理医生" width="110" show-overflow-tooltip />
        <el-table-column label="结果" width="80">
          <template #default="{ row }">
            <el-tag :type="row.ok ? 'success' : 'danger'" size="small" effect="plain">
              {{ row.ok ? '成功' : '失败' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="result" label="说明" show-overflow-tooltip />
      </el-table>
    </el-card>

    <!-- 住院在院状态机（只读：阶段推进由定时巡检对账 HIS 自动完成，页面不暴露开嘱/出院按钮） -->
    <el-card>
      <div class="flex flex-wrap items-center justify-between gap-3">
        <div>
          <div class="flex items-center gap-2 text-sm text-slate-600">
            <span>在院仿真患者</span>
            <span v-if="wardWatch?.watch?.skipped" class="text-slate-400">· {{ wardWatch.watch.skipped }}</span>
          </div>
          <div class="metric-inline mt-2">
            <span>当前在院 <b>{{ wardWatch?.inWard ?? '—' }}</b></span>
            <span>本轮新收 <b>{{ wardWatch?.watch?.admitted ?? '—' }}</b></span>
            <span>推进 <b class="text-ok">{{ wardWatch?.watch?.advanced ?? '—' }}</b></span>
            <span>出院 <b class="text-ok">{{ wardWatch?.watch?.discharged ?? '—' }}</b></span>
            <span>异常 <b :class="wardWatch?.watch?.failed ? 'text-bad' : ''">{{ wardWatch?.watch?.failed ?? '—' }}</b></span>
          </div>
        </div>
      </div>
      <el-table v-if="wardPatients.length" :data="wardPatients" size="small" class="mt-3" empty-text="暂无在院仿真患者">
        <el-table-column prop="patientName" label="患者" width="110" show-overflow-tooltip />
        <el-table-column prop="bedNo" label="床位" width="80" />
        <el-table-column prop="wardName" label="病区" width="120" show-overflow-tooltip />
        <el-table-column label="阶段" width="130">
          <template #default="{ row }">
            <el-tag size="small" effect="plain">{{ stageLabel(row.stage) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="nextAction" label="下一步" show-overflow-tooltip />
        <el-table-column label="在院时长" width="90">
          <template #default="{ row }">{{ row.hoursInWard != null ? row.hoursInWard + 'h' : '—' }}</template>
        </el-table-column>
      </el-table>
    </el-card>

    <div class="grid grid-cols-1 gap-3 xl:grid-cols-3">
      <!-- 漏斗 -->
      <el-card header="环节漏斗">
        <div v-if="funnelRows.length" class="space-y-2">
          <div v-for="row in funnelRows" :key="row.label" class="funnel-row">
            <span class="funnel-label">{{ row.label }}</span>
            <div class="funnel-bar">
              <div class="funnel-fill" :style="{ width: row.pct + '%' }" />
            </div>
            <span class="funnel-val">{{ row.count }}</span>
          </div>
        </div>
        <el-empty v-else description="暂无漏斗数据" :image-size="60" />
      </el-card>

      <!-- 岗位池 -->
      <el-card header="岗位会话池">
        <div v-if="roleEntries.length" class="space-y-3">
          <div v-for="entry in roleEntries" :key="entry.role">
            <div class="mb-1 text-xs text-slate-500">{{ entry.role }}（{{ entry.list.length }}）</div>
            <div class="flex flex-wrap gap-1.5">
              <el-tag v-for="s in entry.list" :key="s" size="small" effect="plain">{{ s }}</el-tag>
            </div>
          </div>
        </div>
        <el-empty v-else description="岗位未初始化" :image-size="60" />
      </el-card>

      <!-- 最近失败 -->
      <el-card header="最近失败记录">
        <el-table :data="failures" size="small" empty-text="暂无失败记录" height="300">
          <el-table-column prop="time" label="时间" width="88" />
          <el-table-column prop="step" label="环节" width="120" show-overflow-tooltip />
          <el-table-column prop="reason" label="原因" show-overflow-tooltip />
        </el-table>
      </el-card>
    </div>
  </div>
</template>

<script setup>
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { getJourneyStatus } from '@/api/simlab'
import { fmtUptime } from '@/lib/simlab'

const status = ref(null)
let pollTimer = null

const metrics = computed(() => status.value?.metrics || {})
const funnel = computed(() => status.value?.funnel || {})
const failures = computed(() => status.value?.recentFailures || [])
const draftWatch = computed(() => status.value?.draftWatch || null)
const draftActions = computed(() => draftWatch.value?.actions || [])
const wardWatch = computed(() => status.value?.wardWatch || null)
const wardPatients = computed(() => wardWatch.value?.patients || [])

const STAGE_LABELS = {
  ADMITTED: '已入院',
  ORDER_WRITTEN: '医嘱已开立',
  ORDER_VERIFIED: '医嘱已校对',
  ASSESSED: '入院评估',
  NURSING_RECORDED: '首班护理',
  ORDERS_EXECUTED: '医嘱执行',
  BILLED: '账单核对',
  SETTLED: '已结算',
  DISCHARGED: '已出院',
  DISCHARGE_READY: '待办出院',
  DEATH_CHAIN: '死亡证明与登记',
}
function stageLabel(stage) {
  return STAGE_LABELS[stage] || stage || '—'
}

const funnelRows = computed(() => {
  const entries = Object.entries(funnel.value)
  const max = Math.max(1, ...entries.map(([, v]) => Number(v) || 0))
  return entries.map(([label, count]) => ({
    label,
    count: Number(count) || 0,
    pct: Math.round(((Number(count) || 0) / max) * 100),
  }))
})

const roleEntries = computed(() =>
  Object.entries(status.value?.roles || {}).map(([role, list]) => ({
    role,
    list: Array.isArray(list) ? list : [],
  })),
)

function modeLabel(mode) {
  if (mode === 'pipeline') return '流水线'
  if (mode === 'journey') return '节奏模式'
  return mode || '—'
}

async function fetchAll() {
  try {
    const res = await getJourneyStatus()
    status.value = res.data
  } catch {
    // 轮询静默
  }
}

onMounted(() => {
  fetchAll()
  pollTimer = setInterval(fetchAll, 3000)
})

onUnmounted(() => clearInterval(pollTimer))
</script>
