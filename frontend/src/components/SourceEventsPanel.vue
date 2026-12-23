<script setup lang="ts">
import type { SourceEventBrief, SourceEventFull } from '@/api/types'
import StatusPill from '@/components/StatusPill.vue'
import { formatDateTimeWithSeconds } from '@/utils/format'
import {
  DEDUP_REVIEW_REASON_LABELS,
  DEDUP_REVIEW_STATUS_LABELS,
  SOURCE_TYPE_LABELS,
  type StatusTone,
} from '@/utils/labels'

defineProps<{ events: Array<SourceEventFull | SourceEventBrief> }>()

function eventTone(status: string | undefined): StatusTone {
  if (status === 'pending') return 'warning'
  if (status === 'resolved_merged' || status === 'resolved_separate') return 'success'
  return 'neutral'
}
</script>

<template>
  <div v-if="events.length === 0" class="empty-inline">无来源事件。</div>
  <div v-else class="source-list">
    <article
      v-for="(event, index) in events"
      :key="'event_row_id' in event ? event.event_row_id : `${event.event_time}-${index}`"
      class="source-card"
    >
      <header>
        <strong>{{ SOURCE_TYPE_LABELS[event.source_type] ?? event.source_type }}</strong>
        <StatusPill
          v-if="'dedup_review_status' in event && event.dedup_review_status"
          :label="DEDUP_REVIEW_STATUS_LABELS[event.dedup_review_status] ?? event.dedup_review_status"
          :tone="eventTone(event.dedup_review_status)"
        />
      </header>
      <p class="event-line">
        <template v-if="'event_type' in event">{{ event.event_type }} · </template>
        {{ formatDateTimeWithSeconds(event.event_time) }}
      </p>
      <p v-if="'source_fault_code' in event && event.source_fault_code" class="detail-line">
        故障码：{{ event.source_fault_code }}
      </p>
      <p v-if="'raw_fault_text' in event && event.raw_fault_text" class="detail-line">
        {{ event.raw_fault_text }}
      </p>
      <p
        v-if="'dedup_review_reason' in event && event.dedup_review_reason"
        class="detail-line"
      >
        复核原因：{{ DEDUP_REVIEW_REASON_LABELS[event.dedup_review_reason] ?? event.dedup_review_reason }}
      </p>
      <p v-if="'review_comment' in event && event.review_comment" class="detail-line">
        复核意见：{{ event.review_comment }}
      </p>
    </article>
  </div>
</template>

<style scoped>
.source-list {
  display: grid;
  gap: 10px;
}

.source-card {
  border: 1px solid var(--eq-line);
  border-radius: 4px;
  background: #fbfcfb;
  padding: 10px 12px;
}

.source-card header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  font-size: 13px;
}

.event-line,
.detail-line {
  margin: 6px 0 0;
  font-size: 12px;
  line-height: 1.5;
  color: var(--eq-ink-soft);
  overflow-wrap: anywhere;
}

.event-line {
  color: var(--eq-muted);
}

.empty-inline {
  margin: 0;
  color: var(--eq-muted);
  font-size: 12px;
  padding: 4px 0;
}
</style>