<template>
  <div class="space-y-3">
    <div class="page-head">
      <div>
        <h2>输液室仿真</h2>
        <div class="page-sub">叫号入座、皮试、输液巡房、续瓶与结算的在院节奏回放</div>
      </div>
    </div>

    <!-- 运行状态 -->
    <el-card>
      <div class="flex flex-wrap items-center justify-between gap-3">
        <div>
          <div class="flex items-center gap-2 text-sm text-slate-600">
            <span class="dot" :class="status?.running ? 'dot-run' : 'dot-stop'" />
            <span>{{ status?.running ? '输液室运行中' : '输液室未启动' }}</span>
            <span v-if="status?.running">· 已运行 {{ fmtUptime(status?.uptimeSec) }}</span>
            <span v-if="status?.remainingSec != null && status?.remainingSec >= 0">
              · 剩余 {{ fmtSec(status?.remainingSec) }}
            </span>
            <span>· 在院 {{ status?.activePatients ?? '—' }} 人</span>
          </div>
          <div class="metric-inline mt-2">
            <span>到院间隔 <b>{{ config?.arrivalSeconds }} 秒</b></span>
            <span>时长 <b>{{ config?.durationMinutes }} 分钟</b></span>
            <span>巡房 <b>{{ config?.roundMinutes }} 分钟</b></span>
            <span>皮试比例 <b>{{ Math.round((config?.skinTestRatio || 0) * 100) }}%</b></span>
            <span>时序倍率 <b>{{ config?.timeScale }}×</b></span>
          </div>
        </div>
      </div>
    </el-card>

    <!-- KPI -->
    <div class="grid grid-cols-2 gap-3 md:grid-cols-5 xl:grid-cols-10">
      <div class="stat-card">
        <div class="stat-k">到院</div>
        <div class="stat-v">{{ metrics?.arrivals ?? '—' }}</div>
      </div>
      <div class="stat-card">
        <div class="stat-k">已完成</div>
        <div class="stat-v text-ok">{{ metrics?.completed ?? '—' }}</div>
      </div>
      <div class="stat-card">
        <div class="stat-k">取消</div>
        <div class="stat-v">{{ metrics?.cancelled ?? '—' }}</div>
      </div>
      <div class="stat-card">
        <div class="stat-k">皮试阳性</div>
        <div class="stat-v text-warn">{{ metrics?.skinPositive ?? '—' }}</div>
      </div>
      <div class="stat-card">
        <div class="stat-k">中止</div>
        <div class="stat-v text-bad">{{ metrics?.aborted ?? '—' }}</div>
      </div>
      <div class="stat-card">
        <div class="stat-k">巡房次数</div>
        <div class="stat-v">{{ metrics?.rounds ?? '—' }}</div>
      </div>
      <div class="stat-card">
        <div class="stat-k">输液费记账</div>
        <div class="stat-v">{{ metrics?.treatmentCharged ?? '—' }}</div>
      </div>
      <div class="stat-card">
        <div class="stat-k">已缴费</div>
        <div class="stat-v text-ok">{{ metrics?.payments ?? '—' }}</div>
      </div>
      <div class="stat-card">
        <div class="stat-k">满座跳过</div>
        <div class="stat-v text-warn">{{ metrics?.skippedFull ?? '—' }}</div>
      </div>
      <div class="stat-card">
        <div class="stat-k">失败</div>
        <div class="stat-v text-bad">{{ metrics?.failures ?? '—' }}</div>
      </div>
    </div>

    <div class="grid grid-cols-1 gap-3 xl:grid-cols-3">
      <!-- 座位占用 -->
      <el-card header="座位占用">
        <div v-if="room" class="kv-grid">
          <div><div class="kv-k">总座位</div><div class="kv-v">{{ room.total ?? '—' }}</div></div>
          <div><div class="kv-k">空闲</div><div class="kv-v text-ok">{{ room.free ?? '—' }}</div></div>
          <div><div class="kv-k">占用</div><div class="kv-v">{{ room.occupied ?? '—' }}</div></div>
          <div><div class="kv-k">停用</div><div class="kv-v">{{ room.disabled ?? '—' }}</div></div>
          <div><div class="kv-k">待皮试</div><div class="kv-v">{{ room.pendingSkinTest ?? '—' }}</div></div>
          <div><div class="kv-k">候诊</div><div class="kv-v">{{ room.waiting ?? '—' }}</div></div>
          <div><div class="kv-k">输液中</div><div class="kv-v">{{ room.infusing ?? '—' }}</div></div>
          <div><div class="kv-k">已完成</div><div class="kv-v">{{ room.finished ?? '—' }}</div></div>
        </div>
        <el-alert v-if="room?.error" :title="room.error" type="warning" :closable="false" show-icon />
        <el-empty v-else-if="!room" description="暂无座位数据" :image-size="60" />
      </el-card>

      <!-- 在院患者 -->
      <el-card class="xl:col-span-2" header="最近在院患者">
        <el-table :data="patients" size="small" empty-text="暂无患者" height="300">
          <el-table-column prop="at" label="时间" width="76" />
          <el-table-column prop="patient" label="患者" width="100" show-overflow-tooltip />
          <el-table-column prop="age" label="年龄" width="60" align="right" />
          <el-table-column prop="seat" label="座位" width="70" />
          <el-table-column prop="drip" label="输液内容" min-width="150" show-overflow-tooltip />
          <el-table-column label="状态" width="90">
            <template #default="{ row }">
              <el-tag :type="row.success ? 'success' : row.status === '中止' ? 'danger' : 'info'" size="small">
                {{ row.status || (row.success ? '成功' : '失败') }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column prop="rounds" label="巡房" width="64" align="right" />
          <el-table-column label="时长" width="90" align="right">
            <template #default="{ row }">{{ fmtSec(row.durationSec) }}</template>
          </el-table-column>
          <el-table-column prop="reason" label="备注" min-width="120" show-overflow-tooltip />
        </el-table>
      </el-card>
    </div>

    <el-card header="最近失败">
      <el-table :data="failures" size="small" empty-text="暂无失败记录" height="220">
        <el-table-column prop="at" label="时间" width="88" />
        <el-table-column prop="patient" label="患者" width="120" show-overflow-tooltip />
        <el-table-column prop="step" label="环节" width="130" show-overflow-tooltip />
        <el-table-column prop="message" label="原因" show-overflow-tooltip />
      </el-table>
    </el-card>
  </div>
</template>

<script setup>
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { getInfusionStatus } from '@/api/simlab'
import { fmtSec, fmtUptime } from '@/lib/simlab'

const status = ref(null)
let pollTimer = null

const config = computed(() => status.value?.config || {})
const metrics = computed(() => status.value?.metrics || {})
const room = computed(() => status.value?.room || null)
const patients = computed(() => status.value?.patients || [])
const failures = computed(() => status.value?.failures || [])

async function fetchAll() {
  try {
    const res = await getInfusionStatus()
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
