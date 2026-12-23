<script setup lang="ts">
import type { RepairCycle } from '@/api/types'
import StatusPill from '@/components/StatusPill.vue'
import { formatDateTimeWithSeconds, formatQuantity } from '@/utils/format'

defineProps<{ cycles: RepairCycle[] }>()
</script>

<template>
  <div v-if="cycles.length === 0" class="empty-inline">尚未开始维修周期。</div>
  <div v-else class="cycle-list">
    <article v-for="cycle in cycles" :key="cycle.id" class="cycle-card">
      <header class="cycle-head">
        <div>
          <strong>维修周期 #{{ cycle.cycle_no }}</strong>
          <StatusPill v-if="cycle.is_rework" label="返工周期" tone="danger" />
        </div>
        <span class="mono-num time">{{ formatDateTimeWithSeconds(cycle.started_at) }} → {{ cycle.ended_at ? formatDateTimeWithSeconds(cycle.ended_at) : '进行中' }}</span>
      </header>
      <div class="cycle-meta">累计暂停 {{ cycle.pause_seconds }} 秒</div>
      <dl v-if="cycle.repair_record" class="record-grid">
        <div class="record-full">
          <dt>故障原因</dt>
          <dd>{{ cycle.repair_record.cause }}</dd>
        </div>
        <div class="record-full">
          <dt>维修措施</dt>
          <dd>{{ cycle.repair_record.measures }}</dd>
        </div>
        <div class="record-full">
          <dt>测试结果</dt>
          <dd>{{ cycle.repair_record.test_result }}</dd>
        </div>
        <div>
          <dt>工时</dt>
          <dd>{{ formatQuantity(cycle.repair_record.labor_hours) }} 小时</dd>
        </div>
        <div>
          <dt>记录时间</dt>
          <dd>{{ formatDateTimeWithSeconds(cycle.repair_record.submitted_at) }}</dd>
        </div>
      </dl>
      <p v-else class="no-record">本周期尚未保存维修记录。</p>
    </article>
  </div>
</template>

<style scoped>
.cycle-list {
  display: grid;
  gap: 12px;
}

.cycle-card {
  border: 1px solid var(--eq-line);
  border-radius: 4px;
  background: #fbfcfb;
  padding: 13px 14px;
}

.cycle-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.cycle-head > div {
  display: flex;
  align-items: center;
  gap: 8px;
}

.time {
  color: var(--eq-muted);
  font-size: 11px;
}

.cycle-meta {
  margin-top: 4px;
  color: var(--eq-muted);
  font-size: 12px;
}

.record-grid {
  margin: 12px 0 0;
  padding-top: 10px;
  border-top: 1px dashed var(--eq-line);
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px 14px;
}

.record-full {
  grid-column: 1 / -1;
}

.record-grid dt {
  color: var(--eq-muted);
  font-size: 11px;
  margin-bottom: 3px;
}

.record-grid dd {
  margin: 0;
  font-size: 13px;
  line-height: 1.6;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}

.no-record,
.empty-inline {
  margin: 10px 0 0;
  color: var(--eq-muted);
  font-size: 12px;
}

.empty-inline {
  margin: 0;
  padding: 4px 0;
}
</style>