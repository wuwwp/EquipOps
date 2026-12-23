<script setup lang="ts">
import type { AcceptanceRecord } from '@/api/types'
import StatusPill from '@/components/StatusPill.vue'
import { formatDateTimeWithSeconds } from '@/utils/format'
import { ACCEPTANCE_RESULT_LABELS } from '@/utils/labels'

defineProps<{ records: AcceptanceRecord[] }>()
</script>

<template>
  <div v-if="records.length === 0" class="empty-inline">尚无验收记录。</div>
  <div v-else class="acceptance-list">
    <article v-for="record in records" :key="record.id" class="acceptance-card">
      <header>
        <StatusPill
          :label="ACCEPTANCE_RESULT_LABELS[record.result] ?? record.result"
          :tone="record.result === 'passed' ? 'success' : 'danger'"
        />
        <span class="mono-num time">{{ formatDateTimeWithSeconds(record.accepted_at) }}</span>
      </header>
      <p v-if="record.rework_reason" class="note rework">返工原因：{{ record.rework_reason }}</p>
      <p v-if="record.comment" class="note">验收意见：{{ record.comment }}</p>
      <p class="meta">维修周期 #{{ record.repair_cycle_id }} · 验收人 #{{ record.accepted_by }}</p>
    </article>
  </div>
</template>

<style scoped>
.acceptance-list {
  display: grid;
  gap: 10px;
}

.acceptance-card {
  border: 1px solid var(--eq-line);
  border-radius: 4px;
  background: #fbfcfb;
  padding: 11px 13px;
}

.acceptance-card header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.time {
  color: var(--eq-muted);
  font-size: 11px;
}

.note {
  margin: 7px 0 0;
  font-size: 12px;
  line-height: 1.55;
  color: var(--eq-ink-soft);
  overflow-wrap: anywhere;
}

.rework {
  color: var(--eq-red);
}

.meta {
  margin: 7px 0 0;
  color: var(--eq-muted);
  font-size: 11px;
}

.empty-inline {
  margin: 0;
  color: var(--eq-muted);
  font-size: 12px;
  padding: 4px 0;
}
</style>