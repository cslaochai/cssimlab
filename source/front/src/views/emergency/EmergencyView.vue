<template>
  <div class="space-y-3">
    <div class="page-head">
      <div>
        <h2>急诊动线仿真</h2>
        <div class="page-sub">登记 → 候诊复评 → 接诊 → 留观 / 转住院 / 离院 / 死亡，全程按 HIS 实时状态回读</div>
      </div>
      <div class="flex items-center gap-2 text-sm text-slate-500">
        <span class="dot" :class="status?.enabled ? 'dot-run' : 'dot-stop'" />
        <span>{{ status?.enabled ? '状态机运行中' : '未启用' }}</span>
        <span v-if="status?.config">· {{ status.config.deptName }} · 每 {{ status.config.tickSeconds }} 秒巡一次</span>
      </div>
    </div>

    <!-- KPI：本轮巡检汇总 -->
    <div class="grid grid-cols-2 gap-3 md:grid-cols-4 xl:grid-cols-8">
      <div class="stat-card">
        <div class="stat-k">在诊</div>
        <div class="stat-v">{{ status?.inFlight ?? '—' }}</div>
      </div>
      <div class="stat-card">
        <div class="stat-k">累计登记</div>
        <div class="stat-v">{{ watch.registered ?? '—' }}</div>
      </div>
      <div class="stat-card">
        <div class="stat-k">复评</div>
        <div class="stat-v text-warn">{{ watch.reevaluated ?? '—' }}</div>
      </div>
      <div class="stat-card">
        <div class="stat-k">接诊</div>
        <div class="stat-v">{{ watch.accepted ?? '—' }}</div>
      </div>
      <div class="stat-card">
        <div class="stat-k">留观</div>
        <div class="stat-v">{{ watch.observed ?? '—' }}</div>
      </div>
      <div class="stat-card">
        <div class="stat-k">转住院</div>
        <div class="stat-v text-ok">{{ watch.admitted ?? '—' }}</div>
      </div>
      <div class="stat-card">
        <div class="stat-k">离院</div>
        <div class="stat-v text-ok">{{ watch.discharged ?? '—' }}</div>
      </div>
      <div class="stat-card">
        <div class="stat-k">异常</div>
        <div class="stat-v text-bad">{{ watch.failed ?? '—' }}</div>
      </div>
    </div>

    <!-- 留观滞留：直读 HIS 的在观单，超时线以上由兜底巡查给转归 -->
    <el-card>
      <template #header>
        <div class="flex items-center justify-between">
          <span>留观滞留</span>
          <span class="text-xs text-slate-400">
            在观 {{ observation?.total ?? '—' }} · 超时 {{ observation?.overdue ?? '—' }} ·
            最长 {{ observation?.maxHours ?? '—' }} 小时 · 超 {{ observation?.overdueMinutes ?? '—' }} 分钟由巡查收尾
          </span>
        </div>
      </template>
      <div class="mb-2 text-xs text-slate-500">
        分档：&lt;24h {{ observation?.buckets?.lt24 ?? 0 }} · 24–48h {{ observation?.buckets?.h24to48 ?? 0 }} ·
        48–72h {{ observation?.buckets?.h48to72 ?? 0 }} · 72–120h {{ observation?.buckets?.h72to120 ?? 0 }} ·
        &gt;120h {{ observation?.buckets?.gt120 ?? 0 }}
        <span v-if="observation?.lastRound?.closedThisRound" class="ml-2 text-ok">
          上轮办结 {{ observation.lastRound.closedThisRound }} 条（收住院 {{ observation.lastRound.admitted }} / 离院 {{ observation.lastRound.discharged }}）
        </span>
      </div>
      <el-table :data="observation?.longest || []" size="small" empty-text="HIS 侧暂无在观患者">
        <el-table-column prop="emergencyNo" label="急诊号" width="110" />
        <el-table-column prop="patientName" label="患者" width="100" show-overflow-tooltip />
        <el-table-column label="分级" width="116">
          <template #default="{ row }">
            <el-tag :type="levelTag(row.triageLevel)" size="small" effect="plain">{{ row.triageLevelText }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="doctorName" label="责任医师" width="96" show-overflow-tooltip />
        <el-table-column prop="bed" label="留观床" width="80" />
        <el-table-column prop="startTime" label="留观开始" width="150" />
        <el-table-column label="已留观" width="100">
          <template #default="{ row }">
            <span :class="row.overdue ? 'text-bad font-semibold' : ''">{{ row.hours }} 小时{{ row.overdue ? ' · 超时' : '' }}</span>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <!-- 在诊仿真患者：只读，阶段推进由定时巡检完成 -->
    <el-card>
      <template #header>
        <div class="flex items-center justify-between">
          <span>在诊仿真患者</span>
          <span class="text-xs text-slate-400">候诊 {{ status?.config?.waitSeconds ?? '—' }} 秒 / 诊治 {{ status?.config?.treatSeconds ?? '—' }} 秒后自动推进</span>
        </div>
      </template>
      <el-table :data="visits" size="small" empty-text="暂无在诊仿真患者">
        <el-table-column prop="emergencyNo" label="急诊号" width="110" />
        <el-table-column prop="patientName" label="患者" width="100" show-overflow-tooltip />
        <el-table-column label="分级" width="116">
          <template #default="{ row }">
            <el-tag :type="levelTag(row.level)" size="small" effect="plain">{{ row.levelText }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="zone" label="区域" width="70" />
        <el-table-column prop="chiefComplaint" label="主诉" min-width="200" show-overflow-tooltip />
        <el-table-column label="绿色通道" width="100">
          <template #default="{ row }">
            <span :class="row.greenChannel && row.greenChannel !== '无' ? 'text-bad' : 'text-slate-400'">
              {{ row.greenChannel || '无' }}
            </span>
          </template>
        </el-table-column>
        <el-table-column prop="doctorName" label="接诊医生" width="96" show-overflow-tooltip />
        <el-table-column label="阶段" width="100">
          <template #default="{ row }">
            <el-tag size="small" :type="stageTag(row.stage)" effect="plain">{{ stageLabel(row.stage) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="nextAction" label="下一步" min-width="160" show-overflow-tooltip />
        <el-table-column label="已等" width="76">
          <template #default="{ row }">{{ row.waitMinutes != null ? row.waitMinutes + ' 分' : '—' }}</template>
        </el-table-column>
        <el-table-column prop="bedNo" label="留观床" width="80" />
      </el-table>
    </el-card>

    <!-- HIS 急诊看板：直接回读 HIS，不是仿真侧缓存 -->
    <el-card>
      <template #header>
        <div class="flex items-center justify-between">
          <span>HIS 急诊看板</span>
          <span class="text-xs text-slate-400">最近 30 条 · 分级/MEWS/超时红标均以 HIS 为准</span>
        </div>
      </template>
      <el-table :data="board" size="small" empty-text="HIS 侧暂无急诊记录">
        <el-table-column prop="emergencyNo" label="急诊号" width="110" />
        <el-table-column label="患者" width="140">
          <template #default="{ row }">
            {{ row.patientName }}<span class="ml-1 text-xs text-slate-400">{{ genderText(row.gender) }} {{ row.age }}岁</span>
          </template>
        </el-table-column>
        <el-table-column label="分级" width="116">
          <template #default="{ row }">
            <el-tag :type="levelTag(row.triageLevel)" size="small" effect="plain">{{ row.triageLevelText }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="zone" label="区域" width="70" />
        <el-table-column prop="chiefComplaint" label="主诉" min-width="200" show-overflow-tooltip />
        <el-table-column prop="greenChannel" label="绿色通道" width="96" />
        <el-table-column prop="doctorName" label="医生" width="96" show-overflow-tooltip />
        <el-table-column label="状态" width="88">
          <template #default="{ row }">
            <el-tag size="small" :type="statusTag(row.emergencyStatus)" effect="plain">{{ statusText(row.emergencyStatus) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="MEWS" width="70">
          <template #default="{ row }">
            <span :class="row.mewsScore >= 5 ? 'text-bad font-semibold' : ''">{{ row.mewsScore }}</span>
          </template>
        </el-table-column>
        <el-table-column label="候诊" width="90">
          <template #default="{ row }">
            <span :class="row.overdueText ? 'text-bad' : ''">
              {{ row.waitMinutes }} 分{{ row.overdueText ? ' · ' + row.overdueText : '' }}
            </span>
          </template>
        </el-table-column>
        <el-table-column prop="observationBed" label="留观床" width="80" />
      </el-table>
    </el-card>

    <!-- 本轮动作 -->
    <el-card header="本轮巡检动作">
      <el-table :data="actions" size="small" empty-text="本轮暂无动作（候诊/留观中会停住，属正常）">
        <el-table-column label="结果" width="80">
          <template #default="{ row }">
            <el-tag :type="row.ok ? 'success' : 'danger'" size="small" effect="plain">{{ row.ok ? '成功' : '失败' }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="stage" label="阶段" width="110" />
        <el-table-column prop="patientName" label="患者" width="100" show-overflow-tooltip />
        <el-table-column prop="message" label="说明" show-overflow-tooltip />
      </el-table>
    </el-card>
  </div>
</template>

<script setup>
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { getEmergencyStatus } from '@/api/simlab'

const status = ref(null)
let pollTimer = null

const watch = computed(() => status.value?.watch || {})
const visits = computed(() => status.value?.visits || [])
const board = computed(() => status.value?.board || [])
const observation = computed(() => status.value?.observation || {})
const actions = computed(() => watch.value?.actions || [])

const STAGE_LABELS = {
  WAITING: '候诊',
  ACCEPTED: '诊治中',
  OBSERVED: '留观',
  DISCHARGED: '已离院',
  ADMITTED: '已转住院',
  DEAD: '死亡',
}

function stageLabel(stage) {
  return STAGE_LABELS[stage] || stage || '—'
}

function stageTag(stage) {
  if (stage === 'OBSERVED') return 'warning'
  if (stage === 'ACCEPTED') return 'primary'
  return 'info'
}

function levelTag(level) {
  if (level === 1) return 'danger'
  if (level === 2) return 'warning'
  if (level === 3) return ''
  return 'info'
}

function statusText(code) {
  return { 1: '候诊', 2: '诊治中', 3: '留观', 4: '转住院', 5: '离院', 6: '死亡' }[code] || '—'
}

function statusTag(code) {
  if (code === 1) return 'warning'
  if (code === 2) return 'primary'
  if (code === 3) return 'warning'
  if (code === 6) return 'danger'
  return 'success'
}

function genderText(g) {
  return { 1: '男', 2: '女' }[g] || '未知'
}

async function fetchAll() {
  try {
    const res = await getEmergencyStatus()
    status.value = res.data
  } catch {
    // 轮询静默
  }
}

onMounted(() => {
  fetchAll()
  pollTimer = setInterval(fetchAll, 5000)
})

onUnmounted(() => clearInterval(pollTimer))
</script>