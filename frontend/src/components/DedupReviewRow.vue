<script setup lang="ts">
import { ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { reviewDedupSourceEvent } from '@/api/endpoints'
import { normalizeApiError } from '@/api/client'
import type { DedupReviewDecision, SourceEventFull } from '@/api/types'
import { useIdempotentAction } from '@/composables/useIdempotentAction'
import { formatDateTimeWithSeconds } from '@/utils/format'
import {
  DEDUP_REVIEW_REASON_LABELS,
  DEDUP_REVIEW_STATUS_LABELS,
  SOURCE_TYPE_LABELS,
} from '@/utils/labels'

const props = defineProps<{ event: SourceEventFull }>()
const emit = defineEmits<{ done: [eventRowId: number] }>()

const action = useIdempotentAction()
const comment = ref('')
const errorMessage = ref('')
const activeDecision = ref<DedupReviewDecision | ''>('')

watch(comment, () => action.resetKey())

async function submit(decision: DedupReviewDecision): Promise<void> {
  if (action.pending.value) return
  errorMessage.value = ''
  const text = comment.value.trim()
  if (!text) {
    errorMessage.value = '请填写复核意见后再提交'
    return
  }
  if (text.length > 500) {
    errorMessage.value = '复核意见不能超过 500 字'
    return
  }
  if (activeDecision.value && activeDecision.value !== decision) {
    action.resetKey()
  }
  activeDecision.value = decision
  try {
    await action.run((key) =>
      reviewDedupSourceEvent(
        props.event.event_row_id,
        { decision, comment: text },
        { idempotencyKey: key },
      ),
    )
    ElMessage.success(decision === 'resolved_merged' ? '已确认并入原工单' : '已判定为不同问题')
    emit('done', props.event.event_row_id)
  } catch (error) {
    const apiError = normalizeApiError(error)
    errorMessage.value = apiError.traceId
      ? `${apiError.message}（追踪号 ${apiError.traceId}）`
      : apiError.message
  }
}
</script>

<template>
  <article class="dedup-row">
    <header class="dedup-head">
      <div class="dedup-tags">
        <strong>{{ SOURCE_TYPE_LABELS[event.source_type] ?? event.source_type }}</strong>
        <span class="mono-num">{{ formatDateTimeWithSeconds(event.event_time) }}</span>
        <span v-if="event.dedup_review_reason" class="reason">
          {{ DEDUP_REVIEW_REASON_LABELS[event.dedup_review_reason] ?? event.dedup_review_reason }}
        </span>
        <span>{{ DEDUP_REVIEW_STATUS_LABELS[event.dedup_review_status] ?? event.dedup_review_status }}</span>
      </div>
      <router-link class="order-link" :to="{ name: 'work-order-detail', params: { id: event.work_order_id } }">
        查看关联工单 #{{ event.work_order_id }}
      </router-link>
    </header>

    <p v-if="event.raw_fault_text" class="raw-text">{{ event.raw_fault_text }}</p>
    <p v-if="event.source_fault_code" class="meta">来源故障码：{{ event.source_fault_code }}</p>

    <div class="dedup-form">
      <el-input
        v-model="comment"
        placeholder="填写复核意见（必填，最多 500 字）"
        maxlength="500"
        :disabled="action.pending.value"
      />
      <div class="dedup-actions">
        <el-button
          type="primary"
          :loading="action.pending.value && activeDecision === 'resolved_merged'"
          :disabled="action.pending.value"
          @click="submit('resolved_merged')"
        >
          并入原工单
        </el-button>
        <el-button
          type="warning"
          plain
          :loading="action.pending.value && activeDecision === 'resolved_separate'"
          :disabled="action.pending.value"
          @click="submit('resolved_separate')"
        >
          判定为不同问题
        </el-button>
      </div>
      <p v-if="errorMessage" class="row-error" role="alert">{{ errorMessage }}</p>
    </div>
  </article>
</template>

<style scoped>
.dedup-row {
  padding: 13px 14px;
  border-bottom: 1px solid var(--eq-line);
}

.dedup-row:last-child {
  border-bottom: 0;
}

.dedup-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.dedup-tags {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  font-size: 12px;
  color: var(--eq-muted);
}

.dedup-tags strong {
  color: var(--eq-ink);
}

.reason {
  padding: 2px 6px;
  border-radius: 3px;
  background: var(--eq-amber-soft, #fbf1df);
  color: #815200;
}

.order-link {
  color: var(--eq-primary);
  font-size: 12px;
  text-decoration: none;
}

.raw-text {
  margin: 9px 0 0;
  font-size: 13px;
  line-height: 1.6;
  color: var(--eq-ink-soft);
  overflow-wrap: anywhere;
}

.meta {
  margin: 5px 0 0;
  color: var(--eq-muted);
  font-size: 11px;
}

.dedup-form {
  margin-top: 10px;
  display: grid;
  gap: 8px;
}

.dedup-actions {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}

.dedup-actions .el-button {
  margin-left: 0;
}

.row-error {
  margin: 0;
  color: var(--eq-red);
  font-size: 12px;
}
</style>