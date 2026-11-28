<template>
  <div class="space-y-3">
    <div class="page-head">
      <div>
        <h2>留痕追溯</h2>
        <div class="page-sub">仿真链路实例、环节事件与当日聚合的只读留痕；进程重启后仍可查到上一次跑到哪、断在哪一步</div>
      </div>
    </div>

    <!-- 筛选 -->
    <el-card>
      <div class="flex flex-wrap items-center gap-3">
        <el-select v-model="filterBiz" placeholder="全部链路" clearable style="width: 170px">
          <el-option v-for="(label, code) in BIZ_TYPE_LABEL" :key="code" :label="label" :value="code" />
        </el-select>
        <el-select v-model="filterStatus" placeholder="全部状态" clearable style="width: 150px">
          <el-option v-for="(label, code) in INSTANCE_STATUS_LABEL" :key="code" :label="label" :value="code" />
        </el-select>
        <el-input v-model="keyword" placeholder="搜索患者 / 单号 / 实例号" clearable style="width: 240px" />
      </div>
    </el-card>

    <!-- 实例列表 -->
    <el-card>
      <el-table :data="filteredList" size="small" empty-text="暂无留痕实例" @row-click="openDetail" highlight-current-row>
        <el-table-column prop="runNo" label="实例号" width="190" />
        <el-table-column label="链路" width="110">
          <template #default="{ row }">{{ bizLabel(row.bizType) }}</template>
        </el-table-column>
        <el-table-column label="标题 / 患者" min-width="160">
          <template #default="{ row }">{{ row.title || row.patientName || '—' }}</template>
        </el-table-column>
        <el-table-column prop="refNo" label="关联单号" width="130">
          <template #default="{ row }">{{ row.refNo || '—' }}</template>
        </el-table-column>
        <el-table-column label="当前环节" width="110">
          <template #default="{ row }">{{ row.stage || '—' }}</template>
        </el-table-column>
        <el-table-column label="下一步待办" width="110">
          <template #default="{ row }">
            <el-tag v-if="row.nextAction" size="small" type="warning" effect="plain">{{ row.nextAction }}</el-tag>
            <span v-else>—</span>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="100">
          <template #default="{ row }">
            <el-tag :type="instanceStatusTag(row.status)" size="small">{{ statusLabel(row.status) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="用时" width="90">
          <template #default="{ row }">{{ fmtSec(row.totalSec) }}</template>
        </el-table-column>
        <el-table-column label="发起时间" width="170">
          <template #default="{ row }">{{ fmtTime(row.startTime) }}</template>
        </el-table-column>
        <el-table-column prop="failReason" label="失败原因" min-width="160" show-overflow-tooltip />
      </el-table>
    </el-card>

    <!-- 当日聚合 -->
    <el-card header="当日指标聚合">
      <el-table :data="dailyList" size="small" empty-text="暂无聚合数据">
        <el-table-column prop="statDate" label="日期" width="120" />
        <el-table-column label="链路" width="110">
          <template #default="{ row }">{{ bizLabel(row.bizType) }}</template>
        </el-table-column>
        <el-table-column prop="metricKey" label="指标" width="140" />
        <el-table-column prop="metricValue" label="数值" width="100" />
      </el-table>
    </el-card>

    <!-- 最近设备事件（含未挂实例的纯设备告警） -->
    <el-card header="最近设备事件">
      <el-table :data="eventList" size="small" empty-text="暂无设备事件">
        <el-table-column label="级别" width="80">
          <template #default="{ row }">
            <el-tag :type="eventLevelTag(row.eventLevel)" size="small">{{ eventLevelLabel(row.eventLevel) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="eventCode" label="事件码" width="150" />
        <el-table-column label="设备" width="130">
          <template #default="{ row }">{{ row.deviceId }}</template>
        </el-table-column>
        <el-table-column label="类型" width="100">
          <template #default="{ row }">{{ row.deviceType }}</template>
        </el-table-column>
        <el-table-column prop="detail" label="明细" min-width="180" show-overflow-tooltip />
        <el-table-column label="关联单号" width="120">
          <template #default="{ row }">{{ row.refNo || '—' }}</template>
        </el-table-column>
        <el-table-column label="时间" width="160">
          <template #default="{ row }">{{ fmtTime(row.eventTime) }}</template>
        </el-table-column>
      </el-table>
    </el-card>

    <!-- 实例详情抽屉 -->
    <el-drawer v-model="drawerOpen" title="实例环节明细" size="520px">
      <div v-if="detail.instance" class="space-y-3">
        <el-descriptions :column="2" border size="small">
          <el-descriptions-item label="实例号">{{ detail.instance.runNo }}</el-descriptions-item>
          <el-descriptions-item label="链路">{{ bizLabel(detail.instance.bizType) }}</el-descriptions-item>
          <el-descriptions-item label="患者">{{ detail.instance.patientName || '—' }}</el-descriptions-item>
          <el-descriptions-item label="科室">{{ detail.instance.deptName || '—' }}</el-descriptions-item>
          <el-descriptions-item label="关联单号">{{ detail.instance.refNo || '—' }}</el-descriptions-item>
          <el-descriptions-item label="状态">
            <el-tag :type="instanceStatusTag(detail.instance.status)" size="small">
              {{ statusLabel(detail.instance.status) }}
            </el-tag>
          </el-descriptions-item>
          <el-descriptions-item label="当前环节">{{ detail.instance.stage || '—' }}</el-descriptions-item>
          <el-descriptions-item label="下一步待办">{{ detail.instance.nextAction || '—' }}</el-descriptions-item>
          <el-descriptions-item label="发起时间">{{ fmtTime(detail.instance.startTime) }}</el-descriptions-item>
          <el-descriptions-item label="结束时间">{{ fmtTime(detail.instance.endTime) }}</el-descriptions-item>
          <el-descriptions-item label="用时">{{ fmtSec(detail.instance.totalSec) }}</el-descriptions-item>
          <el-descriptions-item label="失败原因">{{ detail.instance.failReason || '—' }}</el-descriptions-item>
        </el-descriptions>

        <el-timeline>
          <el-timeline-item
            v-for="s in detail.steps"
            :key="s.id"
            :timestamp="`#${s.seq} · ${fmtTime(s.createTime)} · ${fmtSec(s.ms / 1000)}`"
            :type="s.ok ? 'success' : 'danger'"
          >
            <div class="flex items-center gap-2">
              <span class="font-medium">{{ s.step }}</span>
              <el-tag v-if="s.role" size="small" effect="plain">{{ s.role }}</el-tag>
              <el-tag :type="s.ok ? 'success' : 'danger'" size="small">{{ s.ok ? '通过' : '未过' }}</el-tag>
              <el-tag v-if="s.eventLevel" :type="eventLevelTag(s.eventLevel)" size="small" effect="plain">
                {{ eventLevelLabel(s.eventLevel) }}
              </el-tag>
            </div>
            <div v-if="s.path" class="text-xs text-slate-400">{{ s.path }}</div>
            <div v-if="s.message" class="text-xs" :class="s.ok ? 'text-slate-500' : 'text-bad'">{{ s.message }}</div>
          </el-timeline-item>
        </el-timeline>

        <div v-if="detail.events && detail.events.length" class="mt-4">
          <div class="mb-2 text-sm font-medium">设备事件</div>
          <el-table :data="detail.events" size="small" border>
            <el-table-column label="级别" width="80">
              <template #default="{ row }">
                <el-tag :type="eventLevelTag(row.eventLevel)" size="small">{{ eventLevelLabel(row.eventLevel) }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="eventCode" label="事件码" width="150" />
            <el-table-column label="设备" width="120">
              <template #default="{ row }">{{ row.deviceId }}</template>
            </el-table-column>
            <el-table-column prop="detail" label="明细" min-width="160" show-overflow-tooltip />
            <el-table-column label="时间" width="160">
              <template #default="{ row }">{{ fmtTime(row.eventTime) }}</template>
            </el-table-column>
          </el-table>
        </div>
      </div>
      <el-empty v-else description="选择一行查看明细" />
    </el-drawer>
  </div>
</template>

<script setup>
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { getTraceInstances, getTraceDaily, getTraceInstance, getTraceEvents } from '@/api/simlab'
import {
  BIZ_TYPE_LABEL,
  INSTANCE_STATUS_LABEL,
  instanceStatusTag,
  fmtSec,
  eventLevelTag,
  eventLevelLabel,
} from '@/lib/simlab'

const list = ref([])
const dailyList = ref([])
const eventList = ref([])
const filterBiz = ref('')
const filterStatus = ref('')
const keyword = ref('')
const drawerOpen = ref(false)
const detail = ref({ instance: null, steps: [], events: [] })
let pollTimer = null

const bizLabel = (code) => BIZ_TYPE_LABEL[code] || code || '—'
const statusLabel = (code) => INSTANCE_STATUS_LABEL[code] || code || '—'

function fmtTime(t) {
  if (!t) return '—'
  return String(t).replace('T', ' ').slice(0, 19)
}

const filteredList = computed(() => {
  const kw = keyword.value.trim().toLowerCase()
  return list.value.filter((row) => {
    if (filterBiz.value && row.bizType !== filterBiz.value) return false
    if (filterStatus.value && row.status !== filterStatus.value) return false
    if (kw) {
      const hay = [row.title, row.patientName, row.refNo, row.runNo].join(' ').toLowerCase()
      if (!hay.includes(kw)) return false
    }
    return true
  })
})

async function fetchAll() {
  const [inst, daily, events] = await Promise.allSettled([
    getTraceInstances({ bizType: filterBiz.value || undefined, status: filterStatus.value || undefined, limit: 100 }),
    getTraceDaily(),
    getTraceEvents({ limit: 100 }),
  ])
  if (inst.status === 'fulfilled') list.value = inst.value.data?.list || []
  if (daily.status === 'fulfilled') dailyList.value = daily.value.data?.list || []
  if (events.status === 'fulfilled') eventList.value = events.value.data?.list || []
}

async function openDetail(row) {
  drawerOpen.value = true
  detail.value = { instance: row, steps: [], events: [] }
  const res = await getTraceInstance(row.id)
  if (res.data) {
    detail.value = {
      instance: res.data.instance,
      steps: res.data.steps || [],
      events: res.data.events || [],
    }
  }
}

onMounted(() => {
  fetchAll()
  pollTimer = setInterval(fetchAll, 10000)
})

onUnmounted(() => clearInterval(pollTimer))
</script>
