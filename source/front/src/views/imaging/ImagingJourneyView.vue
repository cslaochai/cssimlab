<template>
  <div class="space-y-3">
    <div class="page-head">
      <div>
        <h2>影像链路</h2>
        <div class="page-sub">
          最近 {{ limit }} 张影像单的八个时点（申请 → 到检 → 上机 → 扫描 → 重建 → 写报告 → 审核 → 发布），
          5 秒自动刷新；缺哪段标灰，只观察不干预
        </div>
      </div>
    </div>

    <!-- KPI -->
    <div class="grid grid-cols-2 gap-3 md:grid-cols-4">
      <div class="stat-card">
        <div class="stat-k">样本单数</div>
        <div class="stat-v">{{ data.samples ?? 0 }}</div>
      </div>
      <div class="stat-card">
        <div class="stat-k">八时点齐全率</div>
        <div class="stat-v" :class="fillClass">{{ data.fillRate ?? 0 }}%</div>
      </div>
      <div class="stat-card">
        <div class="stat-k">时序倒挂</div>
        <div class="stat-v" :class="data.orderViolations ? 'text-red-500' : 'text-ok'">
          {{ data.orderViolations ?? 0 }}
        </div>
      </div>
      <div class="stat-card">
        <div class="stat-k">平均走完时长</div>
        <div class="stat-v">{{ avgMinutes }}</div>
      </div>
    </div>

    <!-- 各时点缺失分布 -->
    <el-card>
      <div class="mb-3 flex items-center justify-between">
        <span class="text-sm text-slate-500">各时点缺失张数</span>
        <span class="text-xs text-slate-400">
          每张 {{ data.pointsPerSample ?? 8 }} 个时点 · HIS 侧 4 个、设备侧 3 个、发布 1 个
        </span>
      </div>
      <div class="grid grid-cols-4 gap-3 md:grid-cols-8">
        <div v-for="(p, code) in data.byPoint" :key="code" class="rounded-lg bg-slate-50 px-3 py-2">
          <div class="text-xs text-slate-500">{{ p.label }}</div>
          <div class="mt-1 text-lg font-semibold" :class="p.missing ? 'text-red-500' : 'text-ok'">
            {{ p.missing }}
          </div>
          <el-progress
            :percentage="missingPct(p.missing)"
            :stroke-width="6"
            :show-text="false"
            :status="p.missing ? 'exception' : 'success'"
          />
        </div>
      </div>
      <div v-if="data.message" class="mt-3 text-xs text-red-500">{{ data.message }}</div>
    </el-card>

    <!-- 明细 -->
    <el-card>
      <el-table :data="data.rows || []" size="small" stripe height="520">
        <el-table-column prop="recordNo" label="检查号" width="160" fixed />
        <el-table-column prop="patientName" label="患者" width="88" />
        <el-table-column prop="itemName" label="项目" min-width="150" show-overflow-tooltip />
        <el-table-column prop="deviceId" label="设备" width="86" />
        <el-table-column prop="statusLabel" label="HIS 状态" width="90" />
        <el-table-column
          v-for="p in pointDefs"
          :key="p.code"
          :label="p.label"
          width="96"
        >
          <template #default="{ row }">
            <span :class="pointOf(row, p.code) ? 'text-slate-700' : 'text-slate-300'">
              {{ pointOf(row, p.code) ? hhmmss(pointOf(row, p.code)) : '—' }}
            </span>
          </template>
        </el-table-column>
        <el-table-column label="齐全" width="70">
          <template #default="{ row }">
            <el-tag size="small" :type="row.filled === 8 ? 'success' : 'info'" effect="plain">
              {{ row.filled }}/8
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="耗时" width="80">
          <template #default="{ row }">
            {{ row.minutes >= 0 ? row.minutes + ' 分' : '—' }}
          </template>
        </el-table-column>
      </el-table>
      <el-empty v-if="!(data.rows || []).length" description="暂无影像检查单" />
    </el-card>

    <!-- 倒挂明细 -->
    <el-card v-if="(data.violations || []).length">
      <div class="mb-2 text-sm text-slate-500">时序倒挂明细（时间戳齐全但顺序错，比缺失更难发现）</div>
      <div v-for="v in data.violations" :key="v.recordNo" class="flex items-center gap-3 py-1 text-xs">
        <span class="font-mono text-slate-500">{{ v.recordNo }}</span>
        <span class="text-slate-700">{{ v.patientName }}</span>
        <span class="text-red-500">{{ v.detail }}</span>
      </div>
    </el-card>
  </div>
</template>

<script setup>
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { getImagingSod } from '@/api/simlab'

const limit = 15
const data = ref({ samples: 0, rows: [], byPoint: {} })
let pollTimer = null

const pointDefs = [
  { code: 'apply', label: '申请' },
  { code: 'arrive', label: '到检' },
  { code: 'start', label: '上机' },
  { code: 'scan', label: '扫描' },
  { code: 'recon', label: '重建' },
  { code: 'report', label: '写报告' },
  { code: 'audit', label: '审核' },
  { code: 'publish', label: '发布' },
]

const fillClass = computed(() => {
  const rate = Number(data.value.fillRate || 0)
  if (rate >= 95) return 'text-ok'
  if (rate >= 80) return 'text-amber-500'
  return 'text-red-500'
})

const avgMinutes = computed(() => {
  const rows = (data.value.rows || []).filter((r) => r.minutes >= 0)
  if (!rows.length) return '—'
  return Math.round(rows.reduce((s, r) => s + r.minutes, 0) / rows.length) + ' 分'
})

function pointOf(row, code) {
  return (row.points || []).find((p) => p.code === code)?.at || ''
}

function hhmmss(at) {
  // "2026-12-04 12:37:41" → "12:37:41"；跨天的单保留日期
  if (at.length >= 19) return at.slice(11, 19)
  return at
}

function missingPct(missing) {
  const total = Number(data.value.samples || 0)
  return total ? Math.round((missing / total) * 100) : 0
}

async function fetchAll() {
  try {
    const res = await getImagingSod(limit)
    data.value = res.data || res
  } catch {
    // 只读观察台：后端不可达时保留上一次快照，不清表
  }
}

onMounted(() => {
  fetchAll()
  pollTimer = setInterval(fetchAll, 5000)
})
onUnmounted(() => clearInterval(pollTimer))
</script>
