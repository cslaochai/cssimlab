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
