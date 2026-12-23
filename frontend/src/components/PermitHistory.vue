<script setup lang="ts">
import { computed } from 'vue'
import type {
  SafetyPermitSummary,
  SafetyPermitVersionFull,
  SafetyPermitVersionTechnician,
} from '@/api/types'
import StatusPill from '@/components/StatusPill.vue'
import { formatDateTimeWithSeconds } from '@/utils/format'
import {
  PERMIT_CHECK_LABELS,
  PERMIT_CHECK_STATUS_LABELS,
  PERMIT_CHECK_TYPE_LABELS,
  PERMIT_RESULT_LABELS,
  PERMIT_RESULT_TONES,
  type StatusTone,
} from '@/utils/labels'

type PermitItem = SafetyPermitVersionFull | SafetyPermitVersionTechnician | SafetyPermitSummary

const props = defineProps<{
  permits: PermitItem[]
}>()

const sortedPermits = computed(() =>
  [...props.permits].sort((a, b) => b.version - a.version),
)

function hasChecks(
  permit: PermitItem,
): permit is SafetyPermitVersionFull | SafetyPermitVersionTechnician {
  return 'checks' in permit
}

function checkTone(status: string): StatusTone {
  if (status === 'satisfied' || status === 'approved') return 'success'
  if (status === 'failed' || status === 'rejected') return 'danger'
  return 'warning'
}
</script>

<template>
  <div v-if="sortedPermits.length === 0" class="empty-inline">尚未生成安全许可版本。</div>
  <div v-else class="permit-list">
    <article v-for="permit in sortedPermits" :key="permit.version" class="permit-card">
      <header class="permit-head">
        <div class="permit-title">
          <strong>许可版本 v{{ permit.version }}</strong>
          <span class="mono-num time">{{ formatDateTimeWithSeconds(permit.evaluated_at) }}</span>
        </div>
        <div class="permit-badges">
          <StatusPill
            :label="PERMIT_RESULT_LABELS[permit.result] ?? permit.result"
            :tone="PERMIT_RESULT_TONES[permit.result] ?? 'neutral'"
          />
          <span v-if="'risk_level' in permit" class="risk-tag">{{ permit.risk_level }} 类风险</span>
        </div>
      </header>

      <div v-if="hasChecks(permit)" class="check-list">
        <div v-for="check in permit.checks" :key="check.id" class="check-item">
          <div class="check-main">
            <span class="check-name">{{ PERMIT_CHECK_LABELS[check.check_code] ?? check.check_code }}</span>
            <span class="check-type">{{ PERMIT_CHECK_TYPE_LABELS[check.check_type] }}</span>
            <StatusPill
              :label="PERMIT_CHECK_STATUS_LABELS[check.status] ?? check.status"
              :tone="checkTone(check.status)"
            />
          </div>
          <p v-if="check.evidence" class="check-note">凭证：{{ check.evidence }}</p>
          <p v-if="'review_comment' in check && check.review_comment" class="check-note">
            审批意见：{{ check.review_comment }}
          </p>
          <p v-if="check.reviewed_at" class="check-time">
            审批时间：{{ formatDateTimeWithSeconds(check.reviewed_at) }}
          </p>
        </div>
      </div>
      <p v-else class="summary-note">当前账号仅展示许可结论摘要，详细检查项和审批意见未下发。</p>
    </article>
  </div>
</template>

<style scoped>
.permit-list {
  display: grid;
  gap: 12px;
}

.permit-card {
  border: 1px solid var(--eq-line);
  border-radius: 4px;
  background: #fbfcfb;
  padding: 13px 14px;
}

.permit-head {
  display: flex;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
  align-items: center;
}

.permit-title {
  display: flex;
  align-items: baseline;
  gap: 10px;
  flex-wrap: wrap;
}

.permit-title strong {
  font-size: 13px;
}

.time {
  color: var(--eq-muted);
  font-size: 11px;
}

.permit-badges {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.risk-tag {
  font-size: 11px;
  color: var(--eq-ink-soft);
  border: 1px solid var(--eq-line);
  border-radius: 3px;
  padding: 2px 6px;
}

.check-list {
  margin-top: 12px;
  display: grid;
  gap: 8px;
}

.check-item {
  border-top: 1px dashed var(--eq-line);
  padding-top: 9px;
}

.check-main {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.check-name {
  font-size: 13px;
  font-weight: 600;
}

.check-type {
  font-size: 11px;
  color: var(--eq-muted);
}

.check-note {
  margin: 5px 0 0;
  color: var(--eq-ink-soft);
  font-size: 12px;
  line-height: 1.55;
  overflow-wrap: anywhere;
}

.check-time {
  margin: 3px 0 0;
  color: var(--eq-muted);
  font-size: 11px;
}

.summary-note,
.empty-inline {
  margin: 0;
  color: var(--eq-muted);
  font-size: 12px;
  line-height: 1.6;
  padding: 4px 0;
}
</style>