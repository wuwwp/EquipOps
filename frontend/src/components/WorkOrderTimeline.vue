<script setup lang="ts">
import { computed } from 'vue'
import type { WorkOrderDetailView } from '@/api/types'
import { formatDateTimeWithSeconds } from '@/utils/format'
import {
  ACCEPTANCE_RESULT_LABELS,
  WORK_ORDER_STATUS_LABELS,
} from '@/utils/labels'

const props = defineProps<{ detail: WorkOrderDetailView }>()

interface TimelineEvent {
  time: string
  title: string
  note?: string
}

const events = computed<TimelineEvent[]>(() => {
  const d = props.detail
  const list: TimelineEvent[] = []
  const push = (time: string | null | undefined, title: string, note?: string) => {
    if (time) list.push({ time, title, note })
  }

  push(d.created_at, '创建工单', `当前状态：${WORK_ORDER_STATUS_LABELS[d.status] ?? d.status}`)
  if ('assigned_at' in d) {
    push(d.assigned_at, '主管派单', d.assigned_to ? `指派给维修工 #${d.assigned_to}` : undefined)
    push(d.accepted_at, '维修工接单', d.assigned_to ? `维修工 #${d.assigned_to}` : undefined)
    push(d.start_repair_at, '开始维修')
    push(d.submit_acceptance_at, '提交验收')
    push(d.accepted_acceptance_at, '验收通过')
    push(d.closed_at, '主管关单')
  }

  for (const cycle of Array.isArray(d.repair_cycles) ? d.repair_cycles : []) {
    const suffix = cycle.is_rework ? '返工周期' : '维修周期'
    push(cycle.started_at, `${suffix} #${cycle.cycle_no} 开始`)
    if (cycle.ended_at) {
      const paused = cycle.pause_seconds > 0 ? `累计暂停 ${cycle.pause_seconds} 秒` : undefined
      push(cycle.ended_at, `${suffix} #${cycle.cycle_no} 结束`, paused)
    }
  }

  for (const record of Array.isArray(d.acceptance_records) ? d.acceptance_records : []) {
    const result = ACCEPTANCE_RESULT_LABELS[record.result] ?? record.result
    const note = record.result === 'rejected' ? record.rework_reason || record.comment || undefined : record.comment || undefined
    push(record.accepted_at, `验收结论：${result}`, note)
  }

  if (d.status === 'cancelled') {
    push(d.updated_at, '工单已取消', d.cancel_reason || undefined)
  }

  return list.sort((a, b) => new Date(a.time).getTime() - new Date(b.time).getTime())
})
</script>

<template>
  <ol class="timeline">
    <li v-for="(event, index) in events" :key="`${event.time}-${index}`" class="timeline-item">
      <span class="timeline-dot" aria-hidden="true" />
      <div class="timeline-body">
        <div class="timeline-head">
          <strong>{{ event.title }}</strong>
          <time class="mono-num">{{ formatDateTimeWithSeconds(event.time) }}</time>
        </div>
        <p v-if="event.note" class="timeline-note">{{ event.note }}</p>
      </div>
    </li>
  </ol>
</template>

<style scoped>
.timeline {
  list-style: none;
  margin: 0;
  padding: 0;
}

.timeline-item {
  position: relative;
  display: grid;
  grid-template-columns: 16px 1fr;
  gap: 10px;
  padding-bottom: 16px;
}

.timeline-item::before {
  content: '';
  position: absolute;
  left: 5px;
  top: 12px;
  bottom: 0;
  width: 1px;
  background: var(--eq-line);
}

.timeline-item:last-child {
  padding-bottom: 0;
}

.timeline-item:last-child::before {
  display: none;
}

.timeline-dot {
  width: 9px;
  height: 9px;
  margin-top: 3px;
  border-radius: 50%;
  background: var(--eq-paper);
  border: 2px solid var(--eq-primary);
  position: relative;
  z-index: 1;
}

.timeline-body {
  min-width: 0;
}

.timeline-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.timeline-head strong {
  font-size: 13px;
}

.timeline-head time {
  color: var(--eq-muted);
  font-size: 11px;
  white-space: nowrap;
}

.timeline-note {
  margin: 4px 0 0;
  color: var(--eq-ink-soft);
  font-size: 12px;
  line-height: 1.55;
  overflow-wrap: anywhere;
}
</style>